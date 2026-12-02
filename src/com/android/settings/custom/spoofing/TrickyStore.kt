/*
 * SPDX-FileCopyrightText: crDroid Android Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.settings.custom.spoofing

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.UserHandle
import android.provider.Settings
import android.security.trickystore.KeyBoxManager
import android.security.trickystore.TrickyStoreService
import android.util.Base64
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import com.android.internal.logging.nano.MetricsProto
import com.android.settings.R
import com.android.settings.SettingsPreferenceFragment
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class TrickyStore : SettingsPreferenceFragment() {

    private var rkpController: DuckRkpPreferenceController? = null
    private var detailsJob: Job? = null

    private val keyboxPicker = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            result.data?.data?.let { uri -> importKeybox(uri) }
        }
    }

    /**
     * Keybox management and Duck RKP share this importer. A plain keybox XML file
     * is stored as that document. A capture is reduced to the keybox XML inside it,
     * or to a keybox built from PEM keys and certificates, before the framework
     * loader checks it.
     */
    private fun importKeybox(uri: Uri) {
        val context = requireContext()
        lifecycleScope.launch {
            val imported = withContext(Dispatchers.IO) {
                runCatching {
                    val xml = KeyBoxManager.extract(readCapture(context, uri))
                    val problem = KeyBoxManager.validate(xml)
                    if (problem != null) {
                        throw IllegalArgumentException(problem)
                    }
                    ActivityManager.getService().setSpoofTrickyStoreKeyBox(
                        Base64.encodeToString(xml.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
                    )
                }
            }
            if (!isAdded) return@launch
            imported.fold(
                onSuccess = {
                    killGms()
                    toast(getString(R.string.ts_keybox_imported))
                    refreshStatus()
                },
                onFailure = {
                    toast(getString(R.string.ts_keybox_extract_failed, it.message ?: ""))
                }
            )
        }
    }

    private fun readCapture(context: Context, uri: Uri): ByteArray {
        context.contentResolver.openInputStream(uri)?.use { input ->
            val out = ByteArrayOutputStream()
            val chunk = ByteArray(8192)
            var total = 0
            while (true) {
                val n = input.read(chunk)
                if (n < 0) break
                total += n
                if (total > MAX_CAPTURE_BYTES) {
                    throw IllegalArgumentException("Capture is larger than 256 KiB")
                }
                out.write(chunk, 0, n)
            }
            return out.toByteArray()
        } ?: throw IllegalArgumentException("Cannot read keybox")
    }

    private val keyboxExport = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode != Activity.RESULT_OK) return@registerForActivityResult
        val uri = result.data?.data ?: return@registerForActivityResult
        val context = requireContext()
        val generated = rkpController?.isActive == true || rkpController?.hasGeneratedKeybox == true
        lifecycleScope.launch {
            val exported = withContext(Dispatchers.IO) {
                runCatching {
                    val xml = exportableKeybox(context, generated)
                    context.contentResolver.openOutputStream(uri)?.use { stream ->
                        stream.write(xml.toByteArray(Charsets.UTF_8))
                    } ?: throw IllegalArgumentException("Could not save the keybox")
                }
            }
            if (!isAdded) return@launch
            exported.fold(
                onSuccess = { toast(getString(R.string.ts_keybox_exported)) },
                onFailure = { toast(getString(R.string.ts_keybox_extract_failed, it.message ?: "")) }
            )
        }
    }

    /**
     * The active keybox, reduced to the document Tricky Store loads. The same
     * check runs on import, so a saved file is accepted on another phone.
     */
    private fun exportableKeybox(context: Context, generated: Boolean): String {
        // Device RKP keeps its keybox in the framework, not in Settings.
        val stored = if (generated) {
            ActivityManager.getService().spoofTrickyStoreKeyBox
        } else {
            Settings.Secure.getString(context.contentResolver, KEYBOX_KEY)
        }
        val decoded = TrickyStoreService.decodeKeybox(stored ?: "")
            ?: throw IllegalArgumentException("No keybox is stored")
        val xml = KeyBoxManager.extract(decoded.toByteArray(Charsets.UTF_8))
        val problem = KeyBoxManager.validate(xml)
        if (problem != null) throw IllegalArgumentException(problem)
        return xml
    }

    private val targetPicker = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            result.data?.data?.let { uri ->
                try {
                    val text = requireContext().contentResolver.openInputStream(uri)?.use { input ->
                        input.readBytes().toString(StandardCharsets.UTF_8)
                    } ?: ""
                    Settings.Secure.putString(
                        requireContext().contentResolver,
                        TARGET_KEY,
                        text
                    )
                    toast(getString(R.string.ts_target_list_imported))
                    refreshStatus()
                } catch (e: Exception) {
                    toast(getString(R.string.ts_failed, e.message ?: ""))
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        addPreferencesFromResource(R.xml.tricky_store)
        rkpController = DuckRkpPreferenceController(this) { refreshStatus() }.also { it.start() }
        findPreference<Preference>("ts_import_keybox")?.isEnabled =
            UserHandle.myUserId() == UserHandle.USER_SYSTEM

        findPreference<Preference>("ts_import_keybox")?.setOnPreferenceClickListener {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }
            keyboxPicker.launch(intent)
            true
        }

        findPreference<Preference>("ts_export_keybox")?.setOnPreferenceClickListener {
            val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "text/xml"
                putExtra(Intent.EXTRA_TITLE, "keybox.xml")
            }
            keyboxExport.launch(intent)
            true
        }

        findPreference<Preference>("ts_delete_keybox")?.setOnPreferenceClickListener {
            showDeleteKeyboxDialog()
            true
        }

        findPreference<Preference>("ts_security_patch")?.setOnPreferenceClickListener {
            showPatchDateDialog()
            true
        }

        findPreference<Preference>("ts_import_targets")?.setOnPreferenceClickListener {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "text/*"
            }
            targetPicker.launch(intent)
            true
        }

        findPreference<PreferenceCategory>("ts_keybox_details_category")?.isVisible = false

        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    private fun refreshStatus() {
        val resolver = requireContext().contentResolver
        val owner = UserHandle.myUserId() == UserHandle.USER_SYSTEM
        val rkpEnabled = rkpController?.isEnabled == true
        val rkpGenerated = rkpController?.hasGeneratedKeybox == true || rkpController?.isActive == true
        val storedKeyboxExists = !Settings.Secure.getString(resolver, KEYBOX_KEY).isNullOrEmpty()
        val keyboxExists = storedKeyboxExists || rkpController?.hasKeybox == true || rkpGenerated

        val targetContent = Settings.Secure.getString(resolver, TARGET_KEY)
        val targetCount = if (!targetContent.isNullOrEmpty()) {
            targetContent.lines().count { it.isNotBlank() }
        } else 0

        findPreference<Preference>("ts_import_keybox")?.summary =
            when {
                rkpGenerated -> getString(R.string.ts_rkp_keybox_stored)
                keyboxExists -> getString(R.string.ts_keybox_installed)
                else -> getString(R.string.ts_no_keybox)
            }

        findPreference<Preference>("ts_export_keybox")?.isEnabled =
            (keyboxExists || rkpGenerated) && owner

        findPreference<Preference>("ts_delete_keybox")?.apply {
            isVisible = !rkpEnabled
            isEnabled = keyboxExists && !rkpEnabled && owner
        }

        findPreference<Preference>("ts_manage_targets")?.summary =
            if (targetCount > 0) getString(R.string.ts_target_apps_count, targetCount)
            else getString(R.string.ts_no_targets)

        val patchDate = Settings.Secure.getString(resolver, PATCH_KEY)
        findPreference<Preference>("ts_security_patch")?.summary =
            if (!patchDate.isNullOrEmpty()) patchDate
            else getString(R.string.ts_no_patch)

        findPreference<Preference>("ts_verification_mode")?.summary = buildVerificationSummary()
        refreshKeyboxDetails()
    }

    /**
     * Describes whichever keybox is in use. Device RKP keeps its generated keybox in
     * the framework, not in Settings, so it is read from there while RKP is active.
     */
    private fun refreshKeyboxDetails() {
        val ctx = context ?: return
        val generated = rkpController?.isActive == true || rkpController?.hasGeneratedKeybox == true
        detailsJob?.cancel()
        detailsJob = lifecycleScope.launch {
            val details = withContext(Dispatchers.IO) {
                runCatching {
                    val stored = if (generated) {
                        ActivityManager.getService().spoofTrickyStoreKeyBox
                    } else {
                        Settings.Secure.getString(ctx.contentResolver, KEYBOX_KEY)
                    }
                    stored?.takeIf { it.isNotEmpty() }
                        ?.let { TrickyStoreService.decodeKeybox(it) }
                        ?.let { KeyboxDetails.analyze(it) }
                }.getOrNull()
            }
            if (isAdded) populateKeyboxDetails(details)
        }
    }

    private fun populateKeyboxDetails(details: KeyboxDetails.Result?) {
        val category = findPreference<PreferenceCategory>("ts_keybox_details_category") ?: return
        category.removeAll()
        category.isVisible = details != null
        if (details == null) return

        val ctx = context ?: return
        fun addRow(label: String, value: String, note: String? = null) {
            category.addPreference(Preference(ctx).apply {
                title = label
                summary = if (note.isNullOrEmpty()) value else "$value\n$note"
                isSelectable = false
                isSingleLineTitle = false
            })
        }

        addRow(
            label = getString(R.string.ts_kb_manufacturer),
            value = details.manufacturer ?: getString(R.string.ts_kb_manufacturer_unknown),
            note = when (details.manufacturerSource) {
                KeyboxDetails.ManufacturerSourceKind.RKP ->
                    getString(R.string.ts_kb_source_rkp)
                KeyboxDetails.ManufacturerSourceKind.SUBJECT ->
                    details.issuerOrganisation
                        ?.let { getString(R.string.ts_kb_source_subject_org, it) }
                        ?: getString(R.string.ts_kb_source_subject)
                KeyboxDetails.ManufacturerSourceKind.NONE ->
                    details.issuerOrganisation
                        ?.let { getString(R.string.ts_kb_source_org_only, it) }
                        ?: getString(R.string.ts_kb_source_none)
            },
        )

        details.teeVendor?.let { vendor ->
            addRow(label = getString(R.string.ts_kb_tee_vendor), value = vendor)
        }

        val software = KeyboxDetails.SecurityLevel.SOFTWARE in details.securityLevels
        addRow(
            label = getString(R.string.ts_kb_security_level),
            value = details.securityLevels
                .map { getString(securityLevelLabel(it)) }
                .joinToString(" \u00b7 "),
            note = getString(
                if (software) R.string.ts_kb_level_software_note else R.string.ts_kb_level_note
            ),
        )

        addRow(
            label = getString(R.string.ts_kb_root),
            value = details.rootLabels.joinToString(" \u00b7 ")
                .ifEmpty { getString(R.string.ts_kb_root_unknown) },
        )

        details.keys.forEach { key ->
            val rkp = key.rkp ?: return@forEach
            addRow(
                label = getString(R.string.ts_kb_rkp_title, key.algorithm),
                value = listOfNotNull(rkp.manufacturer, rkp.validatedEntity)
                    .joinToString(" \u00b7 ")
                    .ifEmpty { getString(R.string.ts_kb_manufacturer_unknown) },
                note = listOfNotNull(
                    rkp.certsIssued?.let { getString(R.string.ts_kb_rkp_certs, it) },
                    rkp.issue?.let { getString(R.string.ts_kb_rkp_issue, it) },
                ).joinToString("\n").takeIf { it.isNotEmpty() },
            )
        }

        details.keys.forEach { key ->
            key.certs.forEachIndexed { index, cert ->
                val role = when {
                    index == 0 -> R.string.ts_kb_cert_attest_key
                    cert.isRoot -> R.string.ts_kb_cert_root
                    else -> R.string.ts_kb_cert_intermediate
                }
                addRow(
                    label = getString(role, key.algorithm, cert.publicKey),
                    value = cert.subject,
                    note = getString(
                        R.string.ts_kb_cert_note,
                        cert.serialHex,
                        KeyboxDetails.formatDate(cert.notBefore),
                        KeyboxDetails.formatDate(cert.notAfter),
                    ),
                )
            }
        }
    }

    private fun securityLevelLabel(level: KeyboxDetails.SecurityLevel): Int = when (level) {
        KeyboxDetails.SecurityLevel.STRONGBOX -> R.string.ts_kb_level_strongbox
        KeyboxDetails.SecurityLevel.TEE -> R.string.ts_kb_level_tee
        KeyboxDetails.SecurityLevel.SOFTWARE -> R.string.ts_kb_level_software
        KeyboxDetails.SecurityLevel.UNKNOWN -> R.string.ts_kb_level_unknown
    }

    private fun buildVerificationSummary(): String {
        val content = Settings.Secure.getString(
            requireContext().contentResolver, TARGET_KEY
        ) ?: return getString(R.string.ts_verification_mode_auto)

        var auto = 0; var cert = 0; var leaf = 0
        content.lines().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isNotBlank()) when {
                trimmed.endsWith("!") -> cert++
                trimmed.endsWith("?") -> leaf++
                else                  -> auto++
            }
        }

        if (auto == 0 && cert == 0 && leaf == 0)
            return getString(R.string.ts_verification_mode_auto)

        return buildList {
            if (auto > 0) add(getString(R.string.ts_verification_auto_count, auto))
            if (cert > 0) add(getString(R.string.ts_verification_cert_count, cert))
            if (leaf > 0) add(getString(R.string.ts_verification_leaf_count, leaf))
        }.joinToString(" · ")
    }

    private fun showDeleteKeyboxDialog() {
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.ts_delete_keybox_title)
            .setMessage(R.string.ts_delete_keybox_message)
            .setPositiveButton(R.string.delete) { _, _ ->
                lifecycleScope.launch {
                    val deleted = withContext(Dispatchers.IO) {
                        runCatching { ActivityManager.getService().setSpoofTrickyStoreKeyBox("") }
                    }
                    if (!isAdded) return@launch
                    deleted.fold(
                        onSuccess = {
                            killGms()
                            toast(getString(R.string.ts_keybox_deleted))
                            refreshStatus()
                        },
                        onFailure = { toast(getString(R.string.ts_failed, it.message ?: "")) }
                    )
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showPatchDateDialog() {
        val current = Settings.Secure.getString(requireContext().contentResolver, PATCH_KEY) ?: ""
        val input = android.widget.EditText(requireContext()).apply {
            setText(current)
            hint = getString(R.string.ts_patch_date_hint)
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            setPadding(48, 24, 48, 24)
        }
        val dialog = AlertDialog.Builder(requireContext())
            .setTitle(R.string.ts_security_patch)
            .setView(input)
            .setPositiveButton(android.R.string.ok, null)
            .setNegativeButton(android.R.string.cancel, null)
            .setNeutralButton(R.string.delete) { _, _ ->
                Settings.Secure.putString(
                    requireContext().contentResolver, PATCH_KEY, "")
                refreshStatus()
            }
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val value = input.text.toString().trim()
                if (value.isNotEmpty() && !TrickyStoreService.isValidPatchValue(value)) {
                    toast(getString(R.string.ts_invalid_patch_date))
                    return@setOnClickListener
                }
                Settings.Secure.putString(
                    requireContext().contentResolver, PATCH_KEY, value)
                refreshStatus()
                dialog.dismiss()
            }
            if (current.isEmpty()) {
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL).isEnabled = false
            }
        }

        dialog.show()
    }

    private fun killGms() {
        try {
            val am = requireContext().getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            am.forceStopPackage(VENDING_PACKAGE)
            am.forceStopPackage(DROIDGUARD_PACKAGE)
            am.forceStopPackage(GMS_PACKAGE)
            am.forceStopPackage(RKPD_PACKAGE)
            // Clear Play Store's cached attestation results so the new
            // keybox/config takes effect immediately (mirrors Specter's gms.sh).
            requireContext().packageManager.clearApplicationUserData(
                VENDING_PACKAGE, null)
        } catch (_: Exception) {}
    }

    private fun toast(msg: String) =
        Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show()

    override fun getMetricsCategory(): Int = MetricsProto.MetricsEvent.VIEW_UNKNOWN

    companion object {
        private const val MAX_CAPTURE_BYTES = 256 * 1024
        private const val KEYBOX_KEY = "spoof_trickystore_keybox"
        private const val TARGET_KEY = TrickyStoreAppSettings.TARGET_KEY
        internal const val PATCH_KEY = "spoof_trickystore_patch"
        private const val VENDING_PACKAGE = "com.android.vending"
        private const val DROIDGUARD_PACKAGE = "com.google.android.gms.unstable"
        private const val GMS_PACKAGE = "com.google.android.gms"
        private const val RKPD_PACKAGE = "com.google.android.rkpdapp"
    }
}

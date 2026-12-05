package com.khahish.app

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.google.firebase.auth.FirebaseAuth
import com.khahish.app.crypto.E2eeDeviceDirectory
import com.khahish.app.crypto.E2eeIdentityTrustStore
import com.khahish.app.crypto.SignedOlmKeyBundle

private data class E2eeDeviceTrustRow(
    val bundle: SignedOlmKeyBundle.Verified,
    val state: E2eeIdentityTrustStore.State
)

/**
 * Shows the signed identity fingerprint for every published device.
 * First-contact trust is pinned only after the user confirms an out-of-band
 * comparison. A changed fingerprint is deliberately blocked here.
 */
@Composable
fun E2eeIdentityVerificationDialog(
    ownerUid: String,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val auth = remember { FirebaseAuth.getInstance() }
    val trustStore = remember(context) { E2eeIdentityTrustStore(context, auth) }
    val directory = remember { E2eeDeviceDirectory(auth) }
    var devices by remember(ownerUid) { mutableStateOf<List<E2eeDeviceTrustRow>>(emptyList()) }
    var loading by remember(ownerUid) { mutableStateOf(true) }
    var error by remember(ownerUid) { mutableStateOf<String?>(null) }
    var pinningDevice by remember(ownerUid) { mutableStateOf<String?>(null) }

    fun loadDevices() {
        loading = true
        error = null
        directory.fetchDeviceBundles(ownerUid)
            .addOnSuccessListener { bundles ->
                try {
                    devices = bundles.map { bundle ->
                        E2eeDeviceTrustRow(
                            bundle = bundle,
                            state = trustStore.inspect(
                                bundle.ownerUid,
                                bundle.deviceId,
                                bundle.identityFingerprint
                            ).state
                        )
                    }
                    loading = false
                } catch (failure: Exception) {
                    error = failure.message ?: "Could not inspect device identity."
                    loading = false
                }
            }
            .addOnFailureListener { failure ->
                error = failure.message ?: "Could not load the signed device directory."
                loading = false
            }
    }

    LaunchedEffect(ownerUid) {
        if (ownerUid.isBlank() || ownerUid == auth.currentUser?.uid) {
            loading = false
            error = "A valid contact account is required."
        } else {
            loadDevices()
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Verify security code") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    "Compare the fingerprint with your contact using a separate trusted channel. " +
                        "A valid signature alone does not mean you have verified this contact."
                )
                if (loading) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        CircularProgressIndicator()
                        Text("Loading signed devices…")
                    }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                devices.forEach { device ->
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text("Device: ${device.bundle.deviceId}", style = MaterialTheme.typography.titleSmall)
                        Text(
                            device.bundle.identityFingerprint.chunked(4).joinToString(" ").uppercase(),
                            style = MaterialTheme.typography.bodySmall
                        )
                        when (device.state) {
                            E2eeIdentityTrustStore.State.TRUSTED -> {
                                Text("Verified on this device", color = MaterialTheme.colorScheme.primary)
                            }
                            E2eeIdentityTrustStore.State.FIRST_CONTACT -> {
                                Text("Not yet verified", color = MaterialTheme.colorScheme.error)
                                TextButton(
                                    enabled = pinningDevice == null,
                                    onClick = {
                                        pinningDevice = device.bundle.deviceId
                                        try {
                                            trustStore.pinFirstContact(
                                                device.bundle.ownerUid,
                                                device.bundle.deviceId,
                                                device.bundle.identityFingerprint
                                            )
                                            devices = devices.map { row ->
                                                if (row.bundle.deviceId == device.bundle.deviceId) {
                                                    row.copy(state = E2eeIdentityTrustStore.State.TRUSTED)
                                                } else row
                                            }
                                        } catch (failure: Exception) {
                                            error = failure.message ?: "Could not save the verification."
                                        } finally {
                                            pinningDevice = null
                                        }
                                    }
                                ) {
                                    Text("I compared this code — verify device")
                                }
                            }
                            E2eeIdentityTrustStore.State.KEY_CHANGED -> {
                                Text(
                                    "WARNING: This device identity changed. Encryption is blocked until " +
                                        "the new fingerprint is verified through a separate trusted process.",
                                    color = MaterialTheme.colorScheme.error
                                )
                                Text(
                                    "Previous fingerprint: " +
                                        (trustStore.inspect(
                                            device.bundle.ownerUid,
                                            device.bundle.deviceId,
                                            device.bundle.identityFingerprint
                                        ).pinnedFingerprint ?: "Unavailable"),
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                        }
                    }
                }
                if (!loading && error == null && devices.isEmpty()) {
                    Text("This contact has not published an E2EE device yet.")
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        }
    )
}

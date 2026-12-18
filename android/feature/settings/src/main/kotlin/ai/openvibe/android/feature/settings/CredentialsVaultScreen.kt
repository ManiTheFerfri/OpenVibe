// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.feature.settings

import ai.openvibe.android.core.security.VaultHealthState
import ai.openvibe.android.credentials.CredentialCatalogSnapshot
import ai.openvibe.android.credentials.CredentialVaultCatalogStore
import ai.openvibe.android.credentials.HostCredentialHelperServer
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicSecureTextField
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp

@Immutable
data class GitHttpsCredentialUiItem(
    val credId: String,
    val label: String,
    val username: String,
    val allowedHosts: List<String>,
    val activeGrantExpiresAtEpochMs: Long? = null,
)

@Immutable
data class SshP256CredentialUiItem(
    val credId: String,
    val label: String,
    val allowedHosts: List<String>,
    val publicKeyFingerprintSha256: String,
    val publicKeyOpenSshLine: String,
    val activeGrantExpiresAtEpochMs: Long? = null,
)

/**
 * UI state for [CredentialsVaultScreen]. Never contains raw PATs or private SSH keys.
 */
@Immutable
data class CredentialsVaultUiState(
    val gitCredentials: List<GitHttpsCredentialUiItem> = emptyList(),
    val sshCredentials: List<SshP256CredentialUiItem> = emptyList(),
    val activeGrantsCount: Int = 0,
    val vaultHealth: VaultHealthState = VaultHealthState.HEALTHY,
    val legacyPendingFilesCount: Int = 0,
    val statusMessage: String? = null,
) {
    companion object {
        fun fromCatalog(
            snapshot: CredentialCatalogSnapshot,
            brokerServer: HostCredentialHelperServer?,
            activeGrantsCount: Int,
            vaultHealth: VaultHealthState,
            legacyPendingFilesCount: Int,
            statusMessage: String? = null,
        ): CredentialsVaultUiState = CredentialsVaultUiState(
            gitCredentials = snapshot.gitCredentials.map { rec ->
                GitHttpsCredentialUiItem(
                    credId = rec.credId,
                    label = rec.label,
                    username = rec.username,
                    allowedHosts = rec.allowedHosts.sorted(),
                    activeGrantExpiresAtEpochMs = brokerServer?.getGitGrantExpiryForCred(rec.credId),
                )
            },
            sshCredentials = snapshot.sshCredentials.map { rec ->
                SshP256CredentialUiItem(
                    credId = rec.credId,
                    label = rec.label,
                    allowedHosts = rec.allowedHosts.sorted(),
                    publicKeyFingerprintSha256 = rec.publicKeyFingerprintSha256,
                    publicKeyOpenSshLine = rec.openSshAuthorizedKeyLine(),
                    activeGrantExpiresAtEpochMs = brokerServer?.getSshGrantExpiryForCred(rec.credId),
                )
            },
            activeGrantsCount = activeGrantsCount,
            vaultHealth = vaultHealth,
            legacyPendingFilesCount = legacyPendingFilesCount,
            statusMessage = statusMessage,
        )
    }
}

@Composable
fun CredentialsVaultScreen(
    uiState: CredentialsVaultUiState,
    onSaveGitPat: (label: String, username: String, allowedHosts: Set<String>, rawPat: CharArray) -> Unit,
    onDeleteGitCred: (credId: String) -> Unit,
    onGenerateSshP256: (label: String, allowedHosts: Set<String>) -> Unit,
    onDeleteSshCred: (credId: String) -> Unit,
    onCopySshPublicKey: (String) -> Unit,
    onRevokeAllGrants: () -> Unit,
    onOpenLegacyImport: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var gitLabel by remember { mutableStateOf("GitHub Personal") }
    var gitUsername by remember { mutableStateOf("x-access-token") }
    var gitHostsRaw by remember { mutableStateOf("github.com") }
    val patFieldState = rememberTextFieldState()
    var sshLabel by remember { mutableStateOf("OpenVibe Android P-256") }
    var sshHostsRaw by remember { mutableStateOf("github.com") }

    DisposableEffect(Unit) {
        onDispose {
            patFieldState.clearText()
        }
    }

    Surface(modifier = modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Zone-1 Credentials Vault",
                        style = MaterialTheme.typography.titleLarge,
                    )
                    TextButton(
                        onClick = onBack,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text("Close")
                    }
                }
            }

            if (uiState.vaultHealth == VaultHealthState.KEY_INVALIDATED_REENTRY_NEEDED) {
                item {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = "Hardware Keystore key was invalidated. Re-enter credentials below.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(12.dp),
                        )
                    }
                }
            }

            if (uiState.legacyPendingFilesCount > 0) {
                item {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "${uiState.legacyPendingFilesCount} legacy credential file(s) parked",
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f),
                            )
                            Button(
                                onClick = onOpenLegacyImport,
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("open_legacy_import_btn"),
                            ) {
                                Text("Import & Wipe")
                            }
                        }
                    }
                }
            }

            item {
                Button(
                    onClick = onRevokeAllGrants,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("revoke_all_grants_btn"),
                ) {
                    Text("Revoke All Grants (${uiState.activeGrantsCount} active)")
                }
            }

            uiState.statusMessage?.let { msg ->
                item {
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }

            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("Add Git HTTPS PAT (Zone-1 Only)", style = MaterialTheme.typography.titleMedium)
                        OutlinedTextField(
                            value = gitLabel,
                            onValueChange = { gitLabel = it },
                            label = { Text("Label") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = gitUsername,
                            onValueChange = { gitUsername = it },
                            label = { Text("Username") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = gitHostsRaw,
                            onValueChange = { gitHostsRaw = it },
                            label = { Text("Allowed HTTPS Hosts (comma-separated)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text("Personal Access Token", style = MaterialTheme.typography.labelMedium)
                        Surface(
                            tonalElevation = 2.dp,
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            BasicSecureTextField(
                                state = patFieldState,
                                textObfuscationMode = TextObfuscationMode.RevealLastTyped,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(12.dp)
                                    .testTag("git_pat_secure_input"),
                            )
                        }
                        Button(
                            onClick = {
                                val chars = patFieldState.text.toString().toCharArray()
                                patFieldState.clearText()
                                val hosts = CredentialVaultCatalogStore.normalizeHosts(
                                    gitHostsRaw.split(',').toSet(),
                                )
                                if (chars.isNotEmpty() && hosts.isNotEmpty()) {
                                    onSaveGitPat(gitLabel, gitUsername, hosts, chars)
                                } else {
                                    chars.fill('\u0000')
                                }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag("save_git_pat_btn"),
                        ) {
                            Text("Save PAT in Keystore Vault")
                        }
                    }
                }
            }

            items(uiState.gitCredentials, key = { it.credId }) { item ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(item.label, style = MaterialTheme.typography.titleSmall)
                        Text("User: ${item.username} • Hosts: ${item.allowedHosts.joinToString()}")
                        Text(
                            text = if (item.activeGrantExpiresAtEpochMs != null) "Proxy grant active (10m)" else "No active grant",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        OutlinedButton(
                            onClick = { onDeleteGitCred(item.credId) },
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text("Delete PAT")
                        }
                    }
                }
            }

            item {
                Spacer(Modifier.height(4.dp))
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("SSH ECDSA P-256 Keys (Zone-1 Signer)", style = MaterialTheme.typography.titleMedium)
                        OutlinedTextField(
                            value = sshLabel,
                            onValueChange = { sshLabel = it },
                            label = { Text("SSH Key Label") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = sshHostsRaw,
                            onValueChange = { sshHostsRaw = it },
                            label = { Text("Allowed Hosts") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Button(
                            onClick = {
                                val hosts = CredentialVaultCatalogStore.normalizeHosts(
                                    sshHostsRaw.split(',').toSet(),
                                )
                                onGenerateSshP256(sshLabel, hosts)
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag("generate_ssh_p256_btn"),
                        ) {
                            Text("Generate ECDSA P-256 SSH Key")
                        }
                    }
                }
            }

            items(uiState.sshCredentials, key = { it.credId }) { item ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(item.label, style = MaterialTheme.typography.titleSmall)
                        Text(
                            text = item.publicKeyFingerprintSha256,
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Text(
                            text = if (item.activeGrantExpiresAtEpochMs != null) "Signing grant active (10m)" else "No active grant",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { onCopySshPublicKey(item.publicKeyOpenSshLine) },
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) {
                                Text("Copy Public Key")
                            }
                            OutlinedButton(
                                onClick = { onDeleteSshCred(item.credId) },
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) {
                                Text("Delete Key")
                            }
                        }
                    }
                }
            }
        }
    }
}

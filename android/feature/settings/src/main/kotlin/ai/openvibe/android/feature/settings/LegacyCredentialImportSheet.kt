// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.feature.settings

import ai.openvibe.android.core.security.EncryptedCredentialsVault
import ai.openvibe.android.credentials.CredentialVaultCatalogStore
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import java.io.File
import java.io.RandomAccessFile
import java.net.URI
import java.nio.file.Files
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64

enum class LegacyCredentialFileKind {
    GIT_CREDENTIALS,
    SSH_PRIVATE_KEY,
    OTHER_UNSUPPORTED,
}

@Immutable
data class PendingLegacyCredentialFile(
    val file: File,
    val relativePath: String,
    val kind: LegacyCredentialFileKind,
    val sizeBytes: Long,
    val sha256Hex: String,
)

data class LegacyImportOutcome(
    val importedGitCreds: Int = 0,
    val importedSshKeys: Int = 0,
    val verifiedSha256Hex: String,
    val securelyDeleted: Boolean,
)

/**
 * Discovers parked legacy credential files under `<filesDir>/security/legacy_creds_pending_import/`
 * and imports supported `.git-credentials` / PKCS#8 ECDSA P-256 keys into Zone-1
 * [EncryptedCredentialsVault] with SHA-256 verification before zero-overwrite deletion (`Section 14.4`).
 */
object LegacyCredentialImportController {
    const val LEGACY_IMPORT_SUBDIR = "security/legacy_creds_pending_import"
    const val MAX_LEGACY_FILE_BYTES: Long = 256L * 1024L

    fun legacyPendingDir(filesDir: File): File = File(filesDir, LEGACY_IMPORT_SUBDIR)

    fun scanPendingFiles(pendingDir: File): List<PendingLegacyCredentialFile> {
        if (!pendingDir.isDirectory || Files.isSymbolicLink(pendingDir.toPath())) return emptyList()
        val rootCanon = pendingDir.canonicalPath
        val prefix = rootCanon + File.separator
        return pendingDir.walkTopDown()
            .onEnter { dir -> !Files.isSymbolicLink(dir.toPath()) }
            .filter { !Files.isSymbolicLink(it.toPath()) && it.isFile && it.length() in 0L..MAX_LEGACY_FILE_BYTES }
            .mapNotNull { file ->
                val canon = runCatching { file.canonicalPath }.getOrNull() ?: return@mapNotNull null
                if (!canon.startsWith(prefix)) return@mapNotNull null
                canon to file
            }
            .sortedBy { it.first }
            .map { (canon, file) ->
                val rel = canon.removePrefix(prefix).replace('\\', '/')
                val bytes = file.readBytes()
                val sha = sha256Hex(bytes)
                val kind = classifyFile(file.name, bytes)
                bytes.fill(0)
                PendingLegacyCredentialFile(
                    file = file,
                    relativePath = rel,
                    kind = kind,
                    sizeBytes = canon.let { file.length() },
                    sha256Hex = sha,
                )
            }
            .toList()
    }

    suspend fun importAndSecureDelete(
        pending: PendingLegacyCredentialFile,
        catalogStore: CredentialVaultCatalogStore,
        vault: EncryptedCredentialsVault,
    ): Result<LegacyImportOutcome> = runCatching {
        require(!Files.isSymbolicLink(pending.file.toPath()) && pending.file.isFile) {
            "Legacy file missing or unsafe symlink: ${pending.relativePath}"
        }
        require(pending.file.length() <= MAX_LEGACY_FILE_BYTES) {
            "Legacy file exceeds $MAX_LEGACY_FILE_BYTES bytes: ${pending.relativePath}"
        }
        val bytes = pending.file.readBytes()
        try {
            val actualSha = sha256Hex(bytes)
            require(actualSha == pending.sha256Hex) {
                "SHA-256 mismatch before legacy import for ${pending.relativePath}"
            }

            var importedGit = 0
            var importedSsh = 0
            when (pending.kind) {
                LegacyCredentialFileKind.GIT_CREDENTIALS -> {
                    val lines = bytes.toString(Charsets.UTF_8).lines()
                    for (rawLine in lines) {
                        val line = rawLine.trim()
                        if (line.isEmpty() || line.startsWith("#")) continue
                        val uri = runCatching { URI(line) }.getOrNull() ?: continue
                        val host = uri.host ?: continue
                        val userInfo = uri.rawUserInfo ?: continue
                        val colon = userInfo.indexOf(':')
                        if (colon <= 0) continue
                        val user = java.net.URLDecoder.decode(userInfo.substring(0, colon), "UTF-8")
                        val token = java.net.URLDecoder.decode(userInfo.substring(colon + 1), "UTF-8").toCharArray()
                        val rec = catalogStore.saveGitHttpsCredential(
                            label = "Imported ($host)",
                            username = user,
                            rawPat = token,
                            allowedHosts = setOf(host),
                        )
                        // Verify vault round-trip before deleting source file
                        val readBack = vault.getSecret(EncryptedCredentialsVault.credGitHttpsSlot(rec.credId))
                        require(!readBack.isNullOrEmpty()) {
                            "Vault round-trip verification failed for ${rec.credId}"
                        }
                        importedGit++
                    }
                    require(importedGit > 0) { "No valid HTTPS entries found in ${pending.relativePath}" }
                }

                LegacyCredentialFileKind.SSH_PRIVATE_KEY -> {
                    val pem = bytes.toString(Charsets.UTF_8)
                    val pkcs8Bytes = decodePkcs8Pem(pem)
                        ?: throw IllegalArgumentException("Legacy SSH key must be PKCS#8 ECDSA P-256 PEM")
                    val kf = KeyFactory.getInstance("EC")
                    val priv = kf.generatePrivate(PKCS8EncodedKeySpec(pkcs8Bytes)) as? ECPrivateKey
                        ?: throw IllegalArgumentException("Only ECDSA P-256 keys can be imported")
                    val ecPub = derivePublicKeyIfPossible(priv)
                        ?: throw IllegalArgumentException("Unable to derive P-256 public point from legacy private key")
                    val rec = catalogStore.storeSshP256KeyBytes(
                        label = "Imported (${pending.file.name})",
                        ecPublicKey = ecPub,
                        pkcs8PrivateKeyBytes = pkcs8Bytes,
                        allowedHosts = setOf("github.com"),
                    )
                    val readBack = vault.getSecretBytes(EncryptedCredentialsVault.credSshPrivkeySlot(rec.credId))
                    require(readBack != null && readBack.isNotEmpty()) {
                        "Vault SSH round-trip verification failed for ${rec.credId}"
                    }
                    readBack.fill(0)
                    importedSsh++
                }

                LegacyCredentialFileKind.OTHER_UNSUPPORTED -> {
                    throw IllegalArgumentException("Unsupported legacy credential format: ${pending.relativePath}")
                }
            }

            val deleted = secureDelete(pending.file)
            LegacyImportOutcome(
                importedGitCreds = importedGit,
                importedSshKeys = importedSsh,
                verifiedSha256Hex = actualSha,
                securelyDeleted = deleted,
            )
        } finally {
            bytes.fill(0)
        }
    }

    fun secureDelete(file: File): Boolean {
        if (!file.exists()) return true
        if (file.isFile) {
            runCatching {
                val len = file.length()
                if (len > 0L) {
                    RandomAccessFile(file, "rw").use { raf ->
                        raf.seek(0L)
                        val zeros = ByteArray(minOf(len.toInt(), 8192))
                        var remaining = len
                        while (remaining > 0L) {
                            val chunk = minOf(remaining, zeros.size.toLong()).toInt()
                            raf.write(zeros, 0, chunk)
                            remaining -= chunk
                        }
                        raf.fd.sync()
                    }
                }
            }
        }
        return file.delete()
    }

    private fun classifyFile(name: String, bytes: ByteArray): LegacyCredentialFileKind {
        if (name == ".git-credentials" || name.endsWith(".git-credentials")) {
            return LegacyCredentialFileKind.GIT_CREDENTIALS
        }
        val text = runCatching { bytes.toString(Charsets.UTF_8) }.getOrDefault("")
        if (text.contains("BEGIN PRIVATE KEY") || text.contains("BEGIN EC PRIVATE KEY")) {
            return LegacyCredentialFileKind.SSH_PRIVATE_KEY
        }
        return LegacyCredentialFileKind.OTHER_UNSUPPORTED
    }

    private fun decodePkcs8Pem(pem: String): ByteArray? {
        val body = pem.lines()
            .filterNot { it.startsWith("-----") || it.isBlank() }
            .joinToString("")
        if (body.isBlank()) return null
        return runCatching { Base64.getDecoder().decode(body) }.getOrNull()
    }

    private fun derivePublicKeyIfPossible(privateKey: ECPrivateKey): ECPublicKey? {
        val params = privateKey.params ?: return null
        val generator = params.generator
        val point = scalarMultiply(generator, privateKey.s, params.curve)
        val pubSpec = ECPublicKeySpec(point, params)
        return KeyFactory.getInstance("EC").generatePublic(pubSpec) as? ECPublicKey
    }

    private fun scalarMultiply(
        g: ECPoint,
        k: java.math.BigInteger,
        curve: java.security.spec.EllipticCurve,
    ): ECPoint {
        val field = curve.field as java.security.spec.ECFieldFp
        val p = field.p
        val a = curve.a
        var result = ECPoint.POINT_INFINITY
        var addend = g
        var scalar = k
        while (scalar.signum() > 0) {
            if (scalar.testBit(0)) {
                result = ecAdd(result, addend, p, a)
            }
            addend = ecDouble(addend, p, a)
            scalar = scalar.shiftRight(1)
        }
        return result
    }

    private fun ecAdd(p1: ECPoint, p2: ECPoint, p: java.math.BigInteger, a: java.math.BigInteger): ECPoint {
        if (p1 == ECPoint.POINT_INFINITY) return p2
        if (p2 == ECPoint.POINT_INFINITY) return p1
        if (p1.affineX == p2.affineX) {
            return if (p1.affineY == p2.affineY) ecDouble(p1, p, a) else ECPoint.POINT_INFINITY
        }
        val dx = p2.affineX.subtract(p1.affineX).mod(p)
        val dy = p2.affineY.subtract(p1.affineY).mod(p)
        val slope = dy.multiply(dx.modInverse(p)).mod(p)
        val rx = slope.multiply(slope).subtract(p1.affineX).subtract(p2.affineX).mod(p)
        val ry = slope.multiply(p1.affineX.subtract(rx)).subtract(p1.affineY).mod(p)
        return ECPoint(rx, ry)
    }

    private fun ecDouble(pt: ECPoint, p: java.math.BigInteger, a: java.math.BigInteger): ECPoint {
        if (pt == ECPoint.POINT_INFINITY) return pt
        val twoY = pt.affineY.shiftLeft(1).mod(p)
        if (twoY.signum() == 0) return ECPoint.POINT_INFINITY
        val num = pt.affineX.multiply(pt.affineX).multiply(java.math.BigInteger.valueOf(3)).add(a).mod(p)
        val slope = num.multiply(twoY.modInverse(p)).mod(p)
        val rx = slope.multiply(slope).subtract(pt.affineX.shiftLeft(1)).mod(p)
        val ry = slope.multiply(pt.affineX.subtract(rx)).subtract(pt.affineY).mod(p)
        return ECPoint(rx, ry)
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}

@Composable
fun LegacyCredentialImportSheet(
    pendingFiles: List<PendingLegacyCredentialFile>,
    onImportAndWipe: (PendingLegacyCredentialFile) -> Unit,
    onDiscardAndWipe: (PendingLegacyCredentialFile) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Import Legacy Credentials", style = MaterialTheme.typography.titleMedium)
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text("Done")
                }
            }
            Text(
                text = "Files in legacy_creds_pending_import/ are SHA-256 verified inside Zone-1 Keystore before secure wipe.",
                style = MaterialTheme.typography.bodySmall,
            )
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(pendingFiles, key = { it.relativePath }) { item ->
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(item.relativePath, style = MaterialTheme.typography.titleSmall)
                            Text(
                                text = "SHA-256: ${item.sha256Hex.take(16)}… (${item.sizeBytes} B)",
                                fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (item.kind != LegacyCredentialFileKind.OTHER_UNSUPPORTED) {
                                    Button(
                                        onClick = { onImportAndWipe(item) },
                                        modifier = Modifier.heightIn(min = 48.dp),
                                    ) {
                                        Text("Import & Wipe")
                                    }
                                }
                                OutlinedButton(
                                    onClick = { onDiscardAndWipe(item) },
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) {
                                    Text("Secure Wipe")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

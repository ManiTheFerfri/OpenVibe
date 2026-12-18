// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.updater

import ai.openvibe.android.core.database.AutonomousUpdateStateDao
import ai.openvibe.android.core.database.AutonomousUpdateStateEntity
import ai.openvibe.android.core.database.UpdaterLifecycleState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

data class ApkDownloadProgress(
    val bytesDownloaded: Long,
    val totalBytes: Long,
    val resumedFromBytes: Long,
    val state: UpdaterLifecycleState,
    val verifiedApkFile: File? = null,
    val errorMessage: String? = null,
)

/**
 * Resumable HTTP `Range` / `If-Range` APK downloader streaming `.apk.part` with Gate 0 `/data`
 * `StatFs` headroom check, `302` redirect-safe GitHub Releases handling (e.g.
 * `release-assets.githubusercontent.com`), and Gate 2 byte-size + constant-time SHA-256 verification
 * before promoting to `.apk` (`Section 7.1`, `7.3`, `7.6`).
 */
class ResumableApkDownloader(
    private val stagingDir: File,
    private val verifier: UpdateSignatureVerifier,
    private val updateStateDao: AutonomousUpdateStateDao? = null,
    private val allowCleartextForTests: Boolean = false,
) {
    private val client: OkHttpClient by lazy {
        val b = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
        if (!allowCleartextForTests) {
            b.connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
        }
        b.build()
    }

    fun downloadOrResumeApk(
        artifact: ManifestArtifact,
        pendingFullRootfsUncompressedBytes: Long = 0L,
        fileNamePrefix: String = "openvibe-update",
    ): Flow<ApkDownloadProgress> = flow {
        stagingDir.mkdirs()
        val partFile = File(stagingDir, "$fileNamePrefix.apk.part")
        val finalFile = File(stagingDir, "$fileNamePrefix.apk")

        // Validate download_url prefix & Gate 0 StatFs headroom before network I/O
        verifier.validateDownloadUrl(artifact.download_url)
        verifier.verifyStorageHeadroom(
            targetDir = stagingDir,
            artifactSizeBytes = artifact.size_bytes,
            pendingFullRootfsUncompressedBytes = pendingFullRootfsUncompressedBytes,
        ).getOrThrow()

        val existingState = updateStateDao?.get() ?: AutonomousUpdateStateEntity()
        val existingLen = if (partFile.isFile) partFile.length().coerceAtMost(artifact.size_bytes) else 0L
        val ifRangeToken = existingState.httpEtagOrLastmod

        updateStateDao?.upsert(
            existingState.copy(
                stagedApkPath = partFile.absolutePath,
                expectedSizeBytes = artifact.size_bytes,
                expectedSha256Hex = artifact.sha256_hex,
                updateStatus = UpdaterLifecycleState.DOWNLOADING_PAYLOAD,
            ),
        )

        val reqBuilder = Request.Builder().url(artifact.download_url).get()
        if (existingLen in 1 until artifact.size_bytes) {
            reqBuilder.header("Range", "bytes=$existingLen-")
            if (!ifRangeToken.isNullOrBlank()) {
                reqBuilder.header("If-Range", ifRangeToken)
            }
        }

        try {
            client.newCall(reqBuilder.build()).execute().use { resp ->
                if (resp.code != 200 && resp.code != 206) {
                    val failedState = (updateStateDao?.get() ?: existingState).copy(
                        updateStatus = UpdaterLifecycleState.DOWNLOAD_FAILED,
                    )
                    updateStateDao?.upsert(failedState)
                    throw IOException("Unexpected HTTP ${resp.code} downloading ${artifact.download_url}")
                }

                val isResume = resp.code == 206 && existingLen > 0L
                val startOffset = if (isResume) existingLen else 0L
                val etagOrLastMod = resp.header("ETag") ?: resp.header("Last-Modified")

                updateStateDao?.upsert(
                    (updateStateDao?.get() ?: existingState).copy(
                        httpEtagOrLastmod = etagOrLastMod,
                        updateStatus = UpdaterLifecycleState.DOWNLOADING_PAYLOAD,
                    ),
                )

                emit(
                    ApkDownloadProgress(
                        bytesDownloaded = startOffset,
                        totalBytes = artifact.size_bytes,
                        resumedFromBytes = startOffset,
                        state = UpdaterLifecycleState.DOWNLOADING_PAYLOAD,
                    ),
                )

                var downloaded = startOffset
                val buf = ByteArray(16 * 1024)
                FileOutputStream(partFile, isResume).use { fos ->
                    resp.body.byteStream().use { input ->
                        var lastEmitBytes = downloaded
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            if (n == 0) continue
                            fos.write(buf, 0, n)
                            downloaded += n
                            if (downloaded - lastEmitBytes >= 64 * 1024 || downloaded >= artifact.size_bytes) {
                                lastEmitBytes = downloaded
                                emit(
                                    ApkDownloadProgress(
                                        bytesDownloaded = downloaded,
                                        totalBytes = artifact.size_bytes,
                                        resumedFromBytes = startOffset,
                                        state = UpdaterLifecycleState.DOWNLOADING_PAYLOAD,
                                    ),
                                )
                            }
                        }
                    }
                    fos.flush()
                    fos.fd.sync()
                }
            }

            updateStateDao?.upsert(
                (updateStateDao?.get() ?: existingState).copy(
                    updateStatus = UpdaterLifecycleState.VERIFYING_APK,
                ),
            )
            emit(
                ApkDownloadProgress(
                    bytesDownloaded = partFile.length(),
                    totalBytes = artifact.size_bytes,
                    resumedFromBytes = existingLen,
                    state = UpdaterLifecycleState.VERIFYING_APK,
                ),
            )

            val verifyRes = verifier.verifyDownloadedApkPayload(
                apkFile = partFile,
                expectedSizeBytes = artifact.size_bytes,
                expectedSha256Hex = artifact.sha256_hex,
            )
            if (verifyRes.isFailure) {
                partFile.delete()
                updateStateDao?.upsert(
                    (updateStateDao?.get() ?: existingState).copy(
                        stagedApkPath = null,
                        updateStatus = UpdaterLifecycleState.APK_VERIFY_FAILED,
                    ),
                )
                throw verifyRes.exceptionOrNull()!!
            }

            if (finalFile.exists()) finalFile.delete()
            if (!partFile.renameTo(finalFile)) {
                partFile.copyTo(finalFile, overwrite = true)
                partFile.delete()
            }
            updateStateDao?.upsert(
                (updateStateDao?.get() ?: existingState).copy(
                    stagedApkPath = finalFile.absolutePath,
                    updateStatus = UpdaterLifecycleState.READY_TO_INSTALL,
                ),
            )
            emit(
                ApkDownloadProgress(
                    bytesDownloaded = finalFile.length(),
                    totalBytes = artifact.size_bytes,
                    resumedFromBytes = existingLen,
                    state = UpdaterLifecycleState.READY_TO_INSTALL,
                    verifiedApkFile = finalFile,
                ),
            )
        } catch (io: IOException) {
            updateStateDao?.upsert(
                (updateStateDao?.get() ?: existingState).copy(
                    updateStatus = UpdaterLifecycleState.DOWNLOAD_PAUSED_RESUMABLE,
                ),
            )
            throw io
        }
    }.flowOn(Dispatchers.IO)
}

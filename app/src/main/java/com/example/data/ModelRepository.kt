package com.example.data

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.provider.DocumentsContract
import java.io.File

data class InstalledModelStatus(
    val spec: TtsModelSpec,
    val isInstalled: Boolean,
    val isRuntimeReady: Boolean = isInstalled,
    val runtimeNote: String? = null,
    val installedSizeBytes: Long,
    val modelDirectory: File,
    val partialDownloadBytes: Long,
    val verifiedFiles: List<String>,
    val missingFiles: List<String>,
)

data class ModelImportResult(
    val importedModels: List<String>,
    val copiedFilesCount: Int,
    val skippedNote: String?,
)

class ModelRepository(private val context: Context) {

    /**
     * Primary app-owned model storage inside `.Sae-tts/models` (requires zero Android permissions
     * and gives native C++ sherpa-onnx direct filesystem read access).
     */
    fun getSaeBaseDir(): File {
        return File(context.filesDir, ".Sae-tts").apply { mkdirs() }
    }

    fun getLegacyExternalBaseDir(): File? {
        return context.getExternalFilesDir(null)
    }

    fun getExternalAppBaseDir(): File = getSaeBaseDir()

    fun getModelsRootDir(): File {
        return File(getSaeBaseDir(), "models").apply { mkdirs() }
    }

    fun getLegacyModelsRootDir(): File? {
        return getLegacyExternalBaseDir()?.let { File(it, "models") }
    }

    /**
     * User-visible Internal Storage path pattern (`Internal storage/.Sae-tts/models`)
     * for manual copying / SAF import on Android 13.
     */
    fun getVisibleInternalStorageHintPath(): String {
        val ext = runCatching { Environment.getExternalStorageDirectory().absolutePath }
            .getOrDefault("/storage/emulated/0")
        return "$ext/.Sae-tts/models"
    }

    fun getModelDir(id: TtsModelId): File {
        return File(getModelsRootDir(), id.storageFolderName)
    }

    fun getDownloadsTempDir(): File {
        return File(getModelsRootDir(), ".downloads").apply { mkdirs() }
    }

    fun getSharedLexiconFile(): File {
        return File(File(getModelsRootDir(), "shared"), ModelManifest.ENGLISH_LEXICON_FILENAME)
    }

    fun getPartialArchiveFile(id: TtsModelId): File {
        return File(getDownloadsTempDir(), "${id.storageFolderName}.tar.bz2.part")
    }

    fun getPartialMetaFile(id: TtsModelId): File {
        return File(getDownloadsTempDir(), "${id.storageFolderName}.meta")
    }

    /**
     * Migrates any previously downloaded models from legacy `Android/data/<pkg>/files/models/`
     * (and directly readable `/storage/emulated/0/.Sae-tts/models/` if permitted) into `.Sae-tts/models/`
     * so users never have to re-download models on upgrade.
     */
    fun migrateExistingModelsIfNeeded() {
        val targetRoot = getModelsRootDir()
        val candidateRoots = buildList {
            getLegacyModelsRootDir()?.let { if (it.exists() && it.isDirectory) add(it) }
            runCatching {
                val publicDotSae = File(Environment.getExternalStorageDirectory(), ".Sae-tts/models")
                if (publicDotSae.exists() && publicDotSae.isDirectory && publicDotSae.canRead()) {
                    add(publicDotSae)
                }
            }
        }

        for (sourceRoot in candidateRoots) {
            if (sourceRoot.absolutePath == targetRoot.absolutePath) continue
            for (spec in ModelManifest.allModels) {
                val targetDir = getModelDir(spec.id)
                val sourceDir = File(sourceRoot, spec.id.storageFolderName)
                if (!targetDir.exists() && sourceDir.exists() && sourceDir.isDirectory) {
                    runCatching {
                        if (!sourceDir.renameTo(targetDir)) {
                            sourceDir.copyRecursively(targetDir, overwrite = false)
                        }
                    }
                }
            }
            val legacyShared = File(sourceRoot, "shared/${ModelManifest.ENGLISH_LEXICON_FILENAME}")
            val targetShared = getSharedLexiconFile()
            if (!targetShared.exists() && legacyShared.exists() && legacyShared.length() > 0L) {
                runCatching {
                    targetShared.parentFile?.mkdirs()
                    legacyShared.copyTo(targetShared, overwrite = false)
                }
            }
        }
    }

    /**
     * Zero-permission Storage Access Framework (SAF) importer.
     * Lets users pick `Internal storage/.Sae-tts/models` (or a single model folder) in Android's
     * folder picker and copies existing models into app-owned `.Sae-tts/models/`.
     */
    fun importModelsFromTreeUri(treeUri: Uri): ModelImportResult {
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val rootChildrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, rootDocId)
        val imported = mutableListOf<String>()
        var filesCopied = 0

        val rootName = getDocumentDisplayName(treeUri, rootDocId).orEmpty()
        val matchedSingleModel = ModelManifest.allModels.firstOrNull {
            it.id.storageFolderName.equals(rootName, ignoreCase = true) ||
                it.identifier.equals(rootName, ignoreCase = true)
        }

        if (matchedSingleModel != null) {
            val destDir = getModelDir(matchedSingleModel.id)
            destDir.mkdirs()
            filesCopied += copyDocumentTreeRecursive(treeUri, rootDocId, destDir)
            imported += matchedSingleModel.displayName
            return ModelImportResult(imported, filesCopied, null)
        }

        val resolver = context.contentResolver
        resolver.query(
            rootChildrenUri,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
            ),
            null,
            null,
            null,
        )?.use { cursor ->
            val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)

            while (cursor.moveToNext()) {
                val docId = cursor.getString(idIdx)
                val name = cursor.getString(nameIdx) ?: continue
                val mime = cursor.getString(mimeIdx) ?: ""
                val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR

                if (isDir) {
                    val targetModel = ModelManifest.allModels.firstOrNull {
                        it.id.storageFolderName.equals(name, ignoreCase = true) ||
                            it.identifier.equals(name, ignoreCase = true)
                    }
                    if (targetModel != null) {
                        val destDir = getModelDir(targetModel.id)
                        destDir.mkdirs()
                        filesCopied += copyDocumentTreeRecursive(treeUri, docId, destDir)
                        imported += targetModel.displayName
                    } else if (name.equals("shared", ignoreCase = true)) {
                        val sharedDir = File(getModelsRootDir(), "shared").apply { mkdirs() }
                        filesCopied += copyDocumentTreeRecursive(treeUri, docId, sharedDir)
                    }
                }
            }
        }

        val note = if (imported.isEmpty()) {
            "No matching model folders found. Expected folders: ${ModelManifest.allModels.joinToString { it.id.storageFolderName }}"
        } else null
        return ModelImportResult(imported, filesCopied, note)
    }

    private fun copyDocumentTreeRecursive(treeUri: Uri, parentDocId: String, destDir: File): Int {
        var count = 0
        val resolver = context.contentResolver
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        resolver.query(
            childrenUri,
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
            ),
            null,
            null,
            null,
        )?.use { cursor ->
            val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            while (cursor.moveToNext()) {
                val childDocId = cursor.getString(idIdx)
                val childName = cursor.getString(nameIdx) ?: continue
                if (childName.contains("..") || childName.contains('/')) continue
                val mime = cursor.getString(mimeIdx) ?: ""
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    val subDir = File(destDir, childName).apply { mkdirs() }
                    count += copyDocumentTreeRecursive(treeUri, childDocId, subDir)
                } else {
                    val outFile = File(destDir, childName)
                    val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childDocId)
                    resolver.openInputStream(docUri)?.use { input ->
                        outFile.outputStream().use { output -> input.copyTo(output) }
                        count++
                    }
                }
            }
        }
        return count
    }

    private fun getDocumentDisplayName(treeUri: Uri, docId: String): String? {
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        return context.contentResolver.query(
            docUri,
            arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }

    fun getAvailableStorageBytes(): Long {
        val dir = getModelsRootDir()
        if (!dir.exists()) dir.mkdirs()
        val stat = StatFs(dir.absolutePath)
        return stat.availableBytes
    }

    fun hasEnoughStorageFor(spec: TtsModelSpec): Boolean {
        val requiredBytes = if (spec.id == TtsModelId.MEKAHIME_AMIKA) {
            (spec.approxDiskMb + 64L) * 1024L * 1024L
        } else {
            (spec.approxDownloadMb + spec.approxDiskMb + 64L) * 1024L * 1024L
        }
        return getAvailableStorageBytes() >= requiredBytes
    }

    fun inspectModel(spec: TtsModelSpec): InstalledModelStatus {
        val dir = getModelDir(spec.id)
        val partialFile = getPartialArchiveFile(spec.id)
        val partialBytes = if (partialFile.exists()) partialFile.length() else 0L

        if (!dir.exists() || !dir.isDirectory) {
            return InstalledModelStatus(
                spec = spec,
                isInstalled = false,
                isRuntimeReady = false,
                runtimeNote = null,
                installedSizeBytes = 0L,
                modelDirectory = dir,
                partialDownloadBytes = partialBytes,
                verifiedFiles = emptyList(),
                missingFiles = spec.requiredRelativeFiles,
            )
        }

        val verified = mutableListOf<String>()
        val missing = mutableListOf<String>()

        when (spec.id) {
            TtsModelId.KITTEN_NANO_V08, TtsModelId.KOKORO_EN_V019 -> {
                val onnx = findOnnxModelFile(dir)
                if (onnx != null) verified += onnx.name else missing += "model.int8.onnx (or *.onnx)"

                for (req in spec.requiredRelativeFiles) {
                    val f = File(dir, req)
                    if (f.exists() && f.length() > 0L) verified += req else missing += req
                }

                val espeakDir = File(dir, "espeak-ng-data")
                val localLexicon = findLexiconFile(dir)
                val sharedLexicon = getSharedLexiconFile().takeIf { it.exists() && it.length() > 0L }
                if (espeakDir.exists() && espeakDir.isDirectory && (espeakDir.list()?.isNotEmpty() == true)) {
                    verified += "espeak-ng-data/"
                } else if (localLexicon != null) {
                    verified += localLexicon.name
                } else if (sharedLexicon != null) {
                    verified += "shared/${sharedLexicon.name}"
                } else {
                    missing += "espeak-ng-data/ or lexicon"
                }
            }

            TtsModelId.SUPERTONIC_3_INT8 -> {
                val componentPairs = listOf(
                    "duration_predictor.int8.onnx" to "duration_predictor.onnx",
                    "text_encoder.int8.onnx" to "text_encoder.onnx",
                    "vector_estimator.int8.onnx" to "vector_estimator.onnx",
                    "vocoder.int8.onnx" to "vocoder.onnx",
                )
                for ((preferred, fallback) in componentPairs) {
                    val f = File(dir, preferred).takeIf { it.exists() && it.length() > 0L }
                        ?: File(dir, fallback).takeIf { it.exists() && it.length() > 0L }
                    if (f != null) verified += f.name else missing += preferred
                }
                for (meta in listOf("tts.json", "unicode_indexer.bin", "voice.bin")) {
                    val f = File(dir, meta)
                    if (f.exists() && f.length() > 0L) verified += meta else missing += meta
                }
            }

            TtsModelId.MEKAHIME_AMIKA -> {
                for (req in spec.requiredRelativeFiles) {
                    val f = File(dir, req)
                    if (f.exists() && f.length() > 0L) verified += req else missing += req
                }
                val refsDir = File(dir, "references")
                val wavCount = refsDir.listFiles()?.count {
                    it.isFile && it.extension.equals("wav", ignoreCase = true) && it.length() > 44L
                } ?: 0
                if (wavCount > 0) {
                    verified += "references/*.wav ($wavCount clips)"
                } else {
                    missing += "references/*.wav"
                }

                val onnxBundle = com.example.tts.GptSovitsTtsEngine.inspectOnnxBundle(dir)
                if (onnxBundle.isReady) {
                    verified += "onnx/ offline runtime bundle (${onnxBundle.onnxDir.listFiles()?.size ?: 0} files)"
                }
            }
        }

        val totalSize = calculateDirectorySize(dir)
        val minSizeBytes = if (spec.id == TtsModelId.MEKAHIME_AMIKA) 10_000_000L else 1_000_000L
        val installed: Boolean
        val runtimeReady: Boolean
        var runtimeNote: String? = null

        if (spec.id == TtsModelId.MEKAHIME_AMIKA) {
            val onnxBundle = com.example.tts.GptSovitsTtsEngine.inspectOnnxBundle(dir)
            val hasRefs = File(dir, "references/emotions.json").exists() &&
                (File(dir, "references").listFiles()?.any { it.isFile && it.extension.equals("wav", true) } == true)
            installed = ((missing.isEmpty() && totalSize > minSizeBytes) || (onnxBundle.isReady && hasRefs && totalSize > minSizeBytes))
            runtimeReady = onnxBundle.isReady && hasRefs
            if (installed && !runtimeReady) {
                runtimeNote = "Offline weights & 69 emotion refs are saved, but offline execution requires exported .onnx graphs in onnx/ (missing: ${onnxBundle.missingFiles.joinToString()}). Export once via scripts/export_mekahime_amika_onnx.py."
                missing += onnxBundle.missingFiles
            }
        } else {
            installed = missing.isEmpty() && totalSize > minSizeBytes
            runtimeReady = installed
        }

        return InstalledModelStatus(
            spec = spec,
            isInstalled = installed,
            isRuntimeReady = runtimeReady,
            runtimeNote = runtimeNote,
            installedSizeBytes = totalSize,
            modelDirectory = dir,
            partialDownloadBytes = partialBytes,
            verifiedFiles = verified,
            missingFiles = missing,
        )
    }

    fun inspectAllModels(): Map<TtsModelId, InstalledModelStatus> {
        migrateExistingModelsIfNeeded()
        return ModelManifest.allModels.associate { it.id to inspectModel(it) }
    }

    fun deleteModel(id: TtsModelId): Boolean {
        val dir = getModelDir(id)
        val staging = File(getModelsRootDir(), ".staging-${id.storageFolderName}")
        val part = getPartialArchiveFile(id)
        val meta = getPartialMetaFile(id)
        if (staging.exists()) staging.deleteRecursively()
        if (part.exists()) part.delete()
        if (meta.exists()) meta.delete()
        return if (dir.exists()) dir.deleteRecursively() else true
    }

    fun clearPartialDownload(id: TtsModelId) {
        getPartialArchiveFile(id).delete()
        getPartialMetaFile(id).delete()
    }

    fun findOnnxModelFile(dir: File): File? {
        val preferred = listOf("model.int8.onnx", "model.onnx", "kitten_tts_nano_v0_8.onnx")
        for (name in preferred) {
            val candidate = File(dir, name)
            if (candidate.exists() && candidate.isFile && candidate.length() > 0L) return candidate
        }
        return dir.listFiles()?.firstOrNull {
            it.isFile && it.extension.equals("onnx", ignoreCase = true) && it.length() > 0L
        }
    }

    fun findLexiconFile(dir: File): File? {
        val candidates = listOf("lexicon-en-us.txt", "lexicon-us-en.txt", "lexicon.txt")
        for (name in candidates) {
            val f = File(dir, name)
            if (f.exists() && f.isFile && f.length() > 0L) return f
        }
        return null
    }

    fun calculateDirectorySize(file: File): Long {
        if (!file.exists()) return 0L
        if (file.isFile) return file.length()
        var sum = 0L
        file.listFiles()?.forEach { child ->
            sum += calculateDirectorySize(child)
        }
        return sum
    }

    fun getModelsTotalSizeBytes(): Long {
        return ModelManifest.allModels.sumOf { spec ->
            val dir = getModelDir(spec.id)
            if (dir.exists()) calculateDirectorySize(dir) else 0L
        }
    }

    fun getPartialDownloadsTotalBytes(): Long {
        val tempDir = getDownloadsTempDir()
        if (!tempDir.exists()) return 0L
        return tempDir.listFiles()?.sumOf { it.length() } ?: 0L
    }

    fun clearAllPartialDownloads(): Int {
        val tempDir = getDownloadsTempDir()
        if (!tempDir.exists()) return 0
        var deleted = 0
        tempDir.listFiles()?.forEach { file ->
            if (file.delete()) deleted++
        }
        return deleted
    }

    fun getSharedLexiconSizeBytes(): Long {
        val lex = getSharedLexiconFile()
        return if (lex.exists() && lex.isFile) lex.length() else 0L
    }

    fun deleteSharedLexicon(): Boolean {
        val lex = getSharedLexiconFile()
        return if (lex.exists()) lex.delete() else true
    }
}

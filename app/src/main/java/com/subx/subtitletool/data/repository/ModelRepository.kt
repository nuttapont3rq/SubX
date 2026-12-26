package com.subx.subtitletool.data.repository

import android.content.Context
import android.net.Uri
import java.io.File

class ModelRepository(private val context: Context) {

    fun modelDir(): File {
        val dir = File(context.getExternalFilesDir("models") ?: context.filesDir, "sensevoice")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun modelOnnxFile(): File = File(modelDir(), "model.onnx")

    fun tokensFile(): File = File(modelDir(), "tokens.txt")

    fun isReady(): Boolean {
        val m = modelOnnxFile()
        val t = tokensFile()
        return m.exists() && m.length() > 1024L && t.exists() && t.length() > 10L
    }

    fun importFile(uri: Uri, target: File): Boolean {
        return runCatching {
            val tmp = File(target.parentFile, "${target.name}.tmp")
            context.contentResolver.openInputStream(uri)?.use { input ->
                tmp.outputStream().use { output ->
                    input.copyTo(output, bufferSize = 64 * 1024)
                }
            } ?: return false
            if (target.exists()) target.delete()
            tmp.renameTo(target)
        }.getOrDefault(false)
    }
}

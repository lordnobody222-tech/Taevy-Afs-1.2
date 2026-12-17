package com.meuport.afs

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

data class MediaMatch(
    val extension: String,
    val label: String,
    val category: String
)

data class AfsEntryInfo(
    val index: Int,
    val name: String,
    val sanitizedName: String,
    val offset: Long,
    val size: Long,
    val isNull: Boolean,
    val detectedMedia: MediaMatch?
)

class AfsArchive(private val file: File) {

    val entries: MutableList<AfsEntryInfo> = mutableListOf()
    private var nameTableOffset: Long = 0L
    private var nameTableEntrySize: Int = 48
    private var hasNameTable: Boolean = false

    fun inspect() {
        entries.clear()
        hasNameTable = false
        nameTableOffset = 0L
        nameTableEntrySize = 48

        if (!file.exists() || !file.isFile || file.length() < 16L) {
            return
        }

        RandomAccessFile(file, "r").use { raf ->
            val fileLen = raf.length()
            val headerBytes = ByteArray(16)
            raf.seek(0L)
            val readHeader = raf.read(headerBytes)
            if (readHeader < 8) return

            val magic = String(headerBytes, 0, minOf(4, readHeader), StandardCharsets.US_ASCII)
            val buf = ByteBuffer.wrap(headerBytes).order(ByteOrder.LITTLE_ENDIAN)

            val entryCount: Int
            val entriesStartOffset: Long

            if (magic == "AFS\u0000" || magic == "AFS ") {
                entryCount = buf.getInt(4).coerceIn(0, 200_000)
                entriesStartOffset = 8L
            } else {
                val candidateCount = buf.getInt(0)
                if (candidateCount > 0 && candidateCount <= 200_000 && 8L + candidateCount.toLong() * 8L <= fileLen) {
                    entryCount = candidateCount
                    entriesStartOffset = 8L
                } else {
                    return
                }
            }

            if (entryCount <= 0) return

            val tableBytesLen = entryCount * 8
            if (entriesStartOffset + tableBytesLen > fileLen) return

            val tableBytes = ByteArray(tableBytesLen)
            raf.seek(entriesStartOffset)
            if (raf.read(tableBytes) != tableBytesLen) return

            val tableBuf = ByteBuffer.wrap(tableBytes).order(ByteOrder.LITTLE_ENDIAN)
            val rawOffsets = LongArray(entryCount)
            val rawSizes = LongArray(entryCount)

            for (i in 0 until entryCount) {
                rawOffsets[i] = tableBuf.getInt(i * 8).toLong() and 0xFFFFFFFFL
                rawSizes[i] = tableBuf.getInt(i * 8 + 4).toLong() and 0xFFFFFFFFL
            }

            // Tabela de nomes opcional logo após os offsets/sizes
            val possibleNamesStart = entriesStartOffset + tableBytesLen
            val nameMap = HashMap<Int, String>(entryCount)

            if (possibleNamesStart + 8L <= fileLen) {
                raf.seek(possibleNamesStart)
                val maybePtrBuf = ByteArray(8)
                if (raf.read(maybePtrBuf) == 8) {
                    val ptrWrap = ByteBuffer.wrap(maybePtrBuf).order(ByteOrder.LITTLE_ENDIAN)
                    val namesOffset = ptrWrap.getInt(0).toLong() and 0xFFFFFFFFL
                    val namesSize = ptrWrap.getInt(4).toLong() and 0xFFFFFFFFL

                    if (namesOffset > 0L && namesOffset < fileLen && namesSize > 0L && namesOffset + namesSize <= fileLen) {
                        val slotSize = (namesSize / entryCount.toLong()).toInt()
                        if (slotSize >= 8 && slotSize <= 256) {
                            hasNameTable = true
                            nameTableOffset = namesOffset
                            nameTableEntrySize = slotSize

                            val namesData = ByteArray((slotSize * entryCount).coerceAtMost(namesSize.toInt()))
                            raf.seek(namesOffset)
                            val readNames = raf.read(namesData)
                            if (readNames >= slotSize) {
                                for (i in 0 until entryCount) {
                                    val start = i * slotSize
                                    if (start + slotSize <= readNames) {
                                        val clean = parseEntryName(namesData, start, slotSize)
                                        if (clean.isNotBlank()) {
                                            nameMap[i] = clean
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            for (i in 0 until entryCount) {
                val off = rawOffsets[i]
                val sz = rawSizes[i]
                val isValidRange = off > 0L && sz > 0L && (off + sz) <= fileLen
                val isNull = !isValidRange

                val rawName = nameMap[i] ?: ""
                val fallbackName = "unnamed_$i.bin"
                val detected = if (!isNull) detectMediaAt(raf, off, sz) else null

                val sanitized = if (rawName.isNotBlank()) {
                    sanitizeFileName(rawName, fallbackName)
                } else {
                    fallbackName
                }

                entries.add(
                    AfsEntryInfo(
                        index = i,
                        name = if (rawName.isNotBlank()) rawName else fallbackName,
                        sanitizedName = sanitized,
                        offset = if (isValidRange) off else 0L,
                        size = if (isValidRange) sz else 0L,
                        isNull = isNull,
                        detectedMedia = detected
                    )
                )
            }
        }
    }

    fun extractSingleEntry(entry: AfsEntryInfo, outputDir: File, preferDetectedMedia: Boolean = false): File? {
        if (entry.isNull || entry.size <= 0L) return null
        if (!outputDir.exists()) outputDir.mkdirs()

        val targetFile = resolveOutputFile(entry, outputDir, preferDetectedMedia)
        RandomAccessFile(file, "r").use { raf ->
            copyRangeToFile(raf, entry.offset, entry.size, targetFile)
        }
        return targetFile
    }

    fun extractEmbeddedMedia(entry: AfsEntryInfo, outputDir: File): File? {
        if (entry.isNull || entry.size <= 0L || entry.detectedMedia == null) return null
        return extractSingleEntry(entry, outputDir, preferDetectedMedia = true)
    }

    fun extractAllTo(
        outputDir: File,
        preferDetectedMedia: Boolean = false,
        isCancelled: () -> Boolean = { false },
        onProgress: (current: Int, total: Int, currentName: String) -> Unit = { _, _, _ -> }
    ): Boolean {
        if (!outputDir.exists()) outputDir.mkdirs()
        val total = entries.size
        if (total == 0) return false

        RandomAccessFile(file, "r").use { raf ->
            for (i in 0 until total) {
                if (isCancelled()) return false
                val entry = entries[i]
                val displayName = if (preferDetectedMedia && entry.detectedMedia != null) {
                    replaceExtension(entry.sanitizedName, entry.detectedMedia.extension)
                } else {
                    entry.sanitizedName
                }
                onProgress(i + 1, total, displayName)

                if (!entry.isNull && entry.size > 0L) {
                    val outFile = resolveOutputFile(entry, outputDir, preferDetectedMedia)
                    copyRangeToFile(raf, entry.offset, entry.size, outFile)
                }
            }
        }
        return !isCancelled()
    }

    fun rebuildFromDirectory(
        inputDir: File,
        outputAfsFile: File,
        isCancelled: () -> Boolean = { false },
        onProgress: (current: Int, total: Int, currentName: String) -> Unit = { _, _, _ -> }
    ): Boolean {
        if (!inputDir.exists() || !inputDir.isDirectory) return false
        if (entries.isEmpty()) inspect()
        val count = entries.size
        if (count == 0) return false

        val parent = outputAfsFile.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()

        val sourceFiles: Array<File?> = Array(count) { idx ->
            val entry = entries[idx]
            findMatchingSourceFile(inputDir, entry, idx)
        }

        val headerSize = 8L + count.toLong() * 8L
        val namesBlockSize = if (hasNameTable) {
            (nameTableEntrySize.toLong() * count.toLong()).coerceAtLeast(8L)
        } else {
            0L
        }
        val namesPtrSize = if (hasNameTable) 8L else 0L
        var currentOffset = align2048(headerSize + namesPtrSize + namesBlockSize)

        val newOffsets = LongArray(count)
        val newSizes = LongArray(count)

        for (i in 0 until count) {
            if (isCancelled()) return false
            val src = sourceFiles[i]
            if (src != null && src.exists() && src.isFile && src.length() > 0L) {
                newOffsets[i] = currentOffset
                newSizes[i] = src.length()
                currentOffset = align2048(currentOffset + src.length())
            } else {
                newOffsets[i] = 0L
                newSizes[i] = 0L
            }
        }

        RandomAccessFile(file, "r").use { refRaf ->
            FileOutputStream(outputAfsFile).use { outStream ->
                val channel = outStream.channel

                // Cabeçalho AFS
                val hdrBuf = ByteBuffer.allocate(8 + count * 8).order(ByteOrder.LITTLE_ENDIAN)
                hdrBuf.put("AFS\u0000".toByteArray(StandardCharsets.US_ASCII))
                hdrBuf.putInt(count)
                for (i in 0 until count) {
                    hdrBuf.putInt(newOffsets[i].toInt())
                    hdrBuf.putInt(newSizes[i].toInt())
                }
                hdrBuf.flip()
                while (hdrBuf.hasRemaining()) {
                    channel.write(hdrBuf)
                }

                // Tabela de nomes preservada (se existir no arquivo de referência)
                if (hasNameTable && namesBlockSize > 0L) {
                    val namesStartActual = 8L + count.toLong() * 8L + 8L
                    val ptrBuf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
                    ptrBuf.putInt(namesStartActual.toInt())
                    ptrBuf.putInt(namesBlockSize.toInt())
                    ptrBuf.flip()
                    while (ptrBuf.hasRemaining()) {
                        channel.write(ptrBuf)
                    }

                    val nameBuf = ByteArray(namesBlockSize.toInt())
                    refRaf.seek(nameTableOffset)
                    refRaf.read(nameBuf, 0, minOf(nameBuf.size, (file.length() - nameTableOffset).toInt().coerceAtLeast(0)))
                    outStream.write(nameBuf)
                }

                // Escrita dos dados de cada entrada
                val buffer = ByteArray(64 * 1024)
                for (i in 0 until count) {
                    if (isCancelled()) return false
                    val src = sourceFiles[i]
                    val label = src?.name ?: entries[i].sanitizedName
                    onProgress(i + 1, count, label)

                    if (newOffsets[i] > 0L && newSizes[i] > 0L && src != null && src.exists()) {
                        val currentPos = channel.position()
                        if (newOffsets[i] > currentPos) {
                            val pad = (newOffsets[i] - currentPos).toInt()
                            outStream.write(ByteArray(pad))
                        }
                        FileInputStream(src).use { fis ->
                            while (true) {
                                if (isCancelled()) return false
                                val read = fis.read(buffer)
                                if (read <= 0) break
                                outStream.write(buffer, 0, read)
                            }
                        }
                    }
                }
                outStream.flush()
            }
        }

        return !isCancelled()
    }

    private fun resolveOutputFile(entry: AfsEntryInfo, outputDir: File, preferDetectedMedia: Boolean): File {
        val baseName = if (preferDetectedMedia && entry.detectedMedia != null) {
            replaceExtension(entry.sanitizedName, entry.detectedMedia.extension)
        } else {
            entry.sanitizedName
        }
        var candidate = File(outputDir, baseName)
        if (!candidate.exists()) return candidate

        val dotIdx = baseName.lastIndexOf('.')
        val prefix = if (dotIdx > 0) baseName.substring(0, dotIdx) else baseName
        val ext = if (dotIdx > 0) baseName.substring(dotIdx) else ""
        var counter = 1
        while (candidate.exists()) {
            candidate = File(outputDir, "${prefix}_$counter$ext")
            counter++
        }
        return candidate
    }

    private fun findMatchingSourceFile(inputDir: File, entry: AfsEntryInfo, index: Int): File? {
        val exactSanitized = File(inputDir, entry.sanitizedName)
        if (exactSanitized.exists() && exactSanitized.isFile) return exactSanitized

        val exactRaw = File(inputDir, entry.name)
        if (exactRaw.exists() && exactRaw.isFile) return exactRaw

        val unnamedBin = File(inputDir, "unnamed_$index.bin")
        if (unnamedBin.exists() && unnamedBin.isFile) return unnamedBin

        val allFiles = inputDir.listFiles()?.filter { it.isFile } ?: return null
        val targetPrefix = "unnamed_${index}."
        return allFiles.firstOrNull {
            it.name.equals(entry.sanitizedName, ignoreCase = true) ||
                it.name.startsWith(targetPrefix, ignoreCase = true)
        }
    }

    private fun copyRangeToFile(raf: RandomAccessFile, offset: Long, length: Long, outFile: File) {
        raf.seek(offset)
        var remaining = length
        val buf = ByteArray(64 * 1024)
        FileOutputStream(outFile).use { fos ->
            while (remaining > 0L) {
                val toRead = minOf(remaining, buf.size.toLong()).toInt()
                val read = raf.read(buf, 0, toRead)
                if (read <= 0) break
                fos.write(buf, 0, read)
                remaining -= read.toLong()
            }
            fos.flush()
        }
    }

    private fun align2048(value: Long): Long {
        val block = 2048L
        val rem = value % block
        return if (rem == 0L) value else value + (block - rem)
    }

    companion object {
        fun parseEntryName(data: ByteArray, offset: Int, maxLen: Int): String {
            var end = offset + maxLen
            for (i in offset until offset + maxLen) {
                if (data[i].toInt() == 0) {
                    end = i
                    break
                }
            }
            if (end <= offset) return ""
            val raw = String(data, offset, end - offset, StandardCharsets.ISO_8859_1).trim()
            if (raw.isEmpty()) return ""
            val printableCount = raw.count { ch -> ch.code in 32..126 }
            if (printableCount < (raw.length * 0.75).toInt() && raw.length > 1) return ""
            return raw
        }

        fun sanitizeFileName(raw: String, fallback: String): String {
            val cleaned = raw.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim()
            if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") return fallback
            return if (cleaned.contains('.')) cleaned else "$cleaned.bin"
        }

        fun replaceExtension(fileName: String, newExt: String): String {
            val cleanExt = newExt.removePrefix(".").lowercase()
            val dotIdx = fileName.lastIndexOf('.')
            val stem = if (dotIdx > 0) fileName.substring(0, dotIdx) else fileName
            return "$stem.$cleanExt"
        }

        fun detectMediaAt(raf: RandomAccessFile, offset: Long, size: Long): MediaMatch? {
            if (size < 4L) return null
            val probeLen = minOf(size, 64L).toInt()
            val bytes = ByteArray(probeLen)
            val prevPos = raf.filePointer
            raf.seek(offset)
            val read = raf.read(bytes, 0, probeLen)
            raf.seek(prevPos)
            if (read < 4) return detectByBytes(bytes.copyOf(read))
            return detectByBytes(bytes.copyOf(read))
        }

        fun detectMediaFromFile(targetFile: File): MediaMatch? {
            if (!targetFile.exists() || !targetFile.isFile || targetFile.length() < 4L) return null
            FileInputStream(targetFile).use { fis ->
                val buf = ByteArray(64)
                val read = fis.read(buf)
                if (read < 4) return null
                return detectByBytes(buf.copyOf(read))
            }
        }

        fun detectByBytes(b: ByteArray): MediaMatch? {
            if (b.size < 4) return null

            // Imagens
            if (b.size >= 8 &&
                b[0] == 0x89.toByte() && b[1] == 0x50.toByte() && b[2] == 0x4E.toByte() && b[3] == 0x47.toByte() &&
                b[4] == 0x0D.toByte() && b[5] == 0x0A.toByte() && b[6] == 0x1A.toByte() && b[7] == 0x0A.toByte()
            ) {
                return MediaMatch("png", "PNG Image", "Image")
            }

            if (b[0] == 0x44.toByte() && b[1] == 0x44.toByte() && b[2] == 0x53.toByte() && b[3] == 0x20.toByte()) {
                return MediaMatch("dds", "DirectDraw Surface", "Image")
            }

            if (b.size >= 3 &&
                b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte()
            ) {
                return MediaMatch("jpg", "JPEG Image", "Image")
            }

            if (b.size >= 6) {
                val sig6 = String(b, 0, 6, StandardCharsets.US_ASCII)
                if (sig6 == "GIF87a" || sig6 == "GIF89a") {
                    return MediaMatch("gif", "GIF Image", "Image")
                }
            }

            if (b[0] == 0x42.toByte() && b[1] == 0x4D.toByte()) {
                return MediaMatch("bmp", "Bitmap Image", "Image")
            }

            if (b.size >= 12 &&
                b[0] == 0x52.toByte() && b[1] == 0x49.toByte() && b[2] == 0x46.toByte() && b[3] == 0x46.toByte() &&
                b[8] == 0x57.toByte() && b[9] == 0x45.toByte() && b[10] == 0x42.toByte() && b[11] == 0x50.toByte()
            ) {
                return MediaMatch("webp", "WebP Image", "Image")
            }

            if (b.size >= 4 &&
                ((b[0] == 0x49.toByte() && b[1] == 0x49.toByte() && b[2] == 0x2A.toByte() && b[3] == 0x00.toByte()) ||
                    (b[0] == 0x4D.toByte() && b[1] == 0x4D.toByte() && b[2] == 0x00.toByte() && b[3] == 0x2A.toByte()))
            ) {
                return MediaMatch("tif", "TIFF Image", "Image")
            }

            if (b.size >= 4 &&
                b[0] == 0x00.toByte() && b[1] == 0x00.toByte() && b[2] == 0x01.toByte() && b[3] == 0x00.toByte()
            ) {
                return MediaMatch("ico", "ICO Icon", "Image")
            }

            if (b[0] == 0x38.toByte() && b[1] == 0x42.toByte() && b[2] == 0x50.toByte() && b[3] == 0x53.toByte()) {
                return MediaMatch("psd", "Photoshop Document", "Image")
            }

            // Áudio
            if (b.size >= 12 &&
                b[0] == 0x52.toByte() && b[1] == 0x49.toByte() && b[2] == 0x46.toByte() && b[3] == 0x46.toByte() &&
                b[8] == 0x57.toByte() && b[9] == 0x41.toByte() && b[10] == 0x56.toByte() && b[11] == 0x45.toByte()
            ) {
                return MediaMatch("wav", "WAV Audio", "Audio")
            }

            if (b[0] == 0x4F.toByte() && b[1] == 0x67.toByte() && b[2] == 0x67.toByte() && b[3] == 0x53.toByte()) {
                return MediaMatch("ogg", "Ogg Audio", "Audio")
            }

            if (b[0] == 0x66.toByte() && b[1] == 0x4C.toByte() && b[2] == 0x61.toByte() && b[3] == 0x43.toByte()) {
                return MediaMatch("flac", "FLAC Audio", "Audio")
            }

            if (b.size >= 3 && b[0] == 0x49.toByte() && b[1] == 0x44.toByte() && b[2] == 0x33.toByte()) {
                return MediaMatch("mp3", "MP3 Audio", "Audio")
            }

            if ((b[0].toInt() and 0xFF) == 0xFF && ((b[1].toInt() and 0xE0) == 0xE0)) {
                return MediaMatch("mp3", "MPEG Audio", "Audio")
            }

            if (b[0] == 0x4D.toByte() && b[1] == 0x54.toByte() && b[2] == 0x68.toByte() && b[3] == 0x64.toByte()) {
                return MediaMatch("mid", "MIDI Audio", "Audio")
            }

            if (b[0] == 0x80.toByte() && b[1] == 0x00.toByte()) {
                return MediaMatch("adx", "CRI ADX Audio", "Audio")
            }

            // Vídeo
            if (b.size >= 12 &&
                b[4] == 0x66.toByte() && b[5] == 0x74.toByte() && b[6] == 0x79.toByte() && b[7] == 0x70.toByte()
            ) {
                val brand = String(b, 8, 4, StandardCharsets.US_ASCII)
                return when {
                    brand.startsWith("3g") -> MediaMatch("3gp", "3GP Video", "Video")
                    brand.startsWith("qt") -> MediaMatch("mov", "QuickTime Video", "Video")
                    brand.startsWith("M4A") || brand.startsWith("M4B") -> MediaMatch("m4a", "M4A Audio", "Audio")
                    else -> MediaMatch("mp4", "MP4 Video", "Video")
                }
            }

            if (b.size >= 12 &&
                b[0] == 0x52.toByte() && b[1] == 0x49.toByte() && b[2] == 0x46.toByte() && b[3] == 0x46.toByte() &&
                b[8] == 0x41.toByte() && b[9] == 0x56.toByte() && b[10] == 0x49.toByte() && b[11] == 0x20.toByte()
            ) {
                return MediaMatch("avi", "AVI Video", "Video")
            }

            if (b[0] == 0x1A.toByte() && b[1] == 0x45.toByte() && b[2] == 0xDF.toByte() && b[3] == 0xA3.toByte()) {
                return MediaMatch("mkv", "Matroska Media", "Video")
            }

            if (b[0] == 0x46.toByte() && b[1] == 0x4C.toByte() && b[2] == 0x56.toByte() && b[3] == 0x01.toByte()) {
                return MediaMatch("flv", "Flash Video", "Video")
            }

            if (b.size >= 16 &&
                b[0] == 0x30.toByte() && b[1] == 0x26.toByte() && b[2] == 0xB2.toByte() && b[3] == 0x75.toByte()
            ) {
                return MediaMatch("wmv", "WMV Media", "Video")
            }

            if (b[0] == 0x00.toByte() && b[1] == 0x00.toByte() && b[2] == 0x01.toByte() &&
                ((b[3].toInt() and 0xFF) == 0xBA || (b[3].toInt() and 0xFF) == 0xB3)
            ) {
                return MediaMatch("mpg", "MPEG Video", "Video")
            }

            // Pacotes / Arquivos
            if (b.size >= 6 &&
                b[0] == 0x37.toByte() && b[1] == 0x7A.toByte() && b[2] == 0xBC.toByte() &&
                b[3] == 0xAF.toByte() && b[4] == 0x27.toByte() && b[5] == 0x1C.toByte()
            ) {
                return MediaMatch("7z", "7-Zip Archive", "Archive")
            }

            if (b[0] == 0x50.toByte() && b[1] == 0x4B.toByte() &&
                ((b[2] == 0x03.toByte() && b[3] == 0x04.toByte()) ||
                    (b[2] == 0x05.toByte() && b[3] == 0x06.toByte()) ||
                    (b[2] == 0x07.toByte() && b[3] == 0x08.toByte()))
            ) {
                return MediaMatch("zip", "ZIP Archive", "Archive")
            }

            if (b.size >= 7 &&
                b[0] == 0x52.toByte() && b[1] == 0x61.toByte() && b[2] == 0x72.toByte() &&
                b[3] == 0x21.toByte() && b[4] == 0x1A.toByte() && b[5] == 0x07.toByte()
            ) {
                return MediaMatch("rar", "RAR Archive", "Archive")
            }

            if (b[0] == 0x1F.toByte() && b[1] == 0x8B.toByte()) {
                return MediaMatch("gz", "GZip Archive", "Archive")
            }

            if (b[0] == 0x41.toByte() && b[1] == 0x46.toByte() && b[2] == 0x53.toByte()) {
                return MediaMatch("afs", "AFS Archive", "Archive")
            }

            return null
        }
    }
}
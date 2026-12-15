package com.example.kotp.nativebridge

import java.io.File

/**
 * 薄層 JNI 橋接類別，載入由 `kotp-encoder-jni` 編譯之 `libkotp_encoder_jni.so`。
 *
 * - Android APK：由 `app/src/main/jniLibs/<abi>/libkotp_encoder_jni.so` 透過 `System.loadLibrary` 自動載入。
 * - 本機 JVM / Robolectric 測試：支援 `java.library.path` 或系統屬性 `kotp.rustJniLibPath` 載入主機版 `.so`。
 * - 無 `.so` 環境（如未預裝 Rust/NDK 的雲端預覽容器）：安全記錄載入狀態而不於類別初始化時拋出致命例外。
 */
object RustKotpJni {
    const val LIBRARY_NAME: String = "kotp_encoder_jni"

    const val COMP_AUTO: Int = -1
    const val COMP_RAW: Int = 0
    const val COMP_DEFLATE: Int = 1

    private val loadResult: LoadResult by lazy { loadNativeLibrary() }

    val isLoaded: Boolean
        get() = loadResult.loaded

    val loadErrorMessage: String?
        get() = loadResult.errorMessage

    val nativeVersionOrNull: String?
        get() = if (isLoaded) runCatching { nativeVersion() }.getOrNull() else null

    private data class LoadResult(
        val loaded: Boolean,
        val errorMessage: String?
    )

    private fun loadNativeLibrary(): LoadResult {
        val explicitPath = System.getProperty("kotp.rustJniLibPath")?.takeIf { it.isNotBlank() }
            ?: System.getenv("KOTP_RUST_JNI_LIB_PATH")?.takeIf { it.isNotBlank() }
        if (explicitPath != null) {
            val file = File(explicitPath)
            if (file.isFile) {
                return loadFromFileWithClassLoaderFallback(file)
            }
        }

        return try {
            System.loadLibrary(LIBRARY_NAME)
            LoadResult(loaded = true, errorMessage = null)
        } catch (t: Throwable) {
            if (isAlreadyLoadedInAnotherClassLoader(t)) {
                val discovered = findLibraryInJavaLibraryPath()
                if (discovered != null) {
                    return loadFromIsolatedTempCopy(discovered, t)
                }
            }
            LoadResult(
                loaded = false,
                errorMessage = "lib$LIBRARY_NAME.so unavailable (${t.javaClass.simpleName}: ${t.message})"
            )
        }
    }

    private fun loadFromFileWithClassLoaderFallback(file: File): LoadResult {
        return try {
            System.load(file.absolutePath)
            LoadResult(loaded = true, errorMessage = null)
        } catch (t: Throwable) {
            if (isAlreadyLoadedInAnotherClassLoader(t)) {
                loadFromIsolatedTempCopy(file, t)
            } else {
                LoadResult(
                    loaded = false,
                    errorMessage = "System.load(${file.absolutePath}) failed: ${t.message}"
                )
            }
        }
    }

    private fun loadFromIsolatedTempCopy(sourceFile: File, originalError: Throwable): LoadResult {
        return try {
            val dotIdx = sourceFile.name.lastIndexOf('.')
            val suffix = if (dotIdx >= 0) sourceFile.name.substring(dotIdx) else ".so"
            val tempFile = File.createTempFile("lib${LIBRARY_NAME}_", suffix)
            tempFile.deleteOnExit()
            sourceFile.copyTo(tempFile, overwrite = true)
            tempFile.setReadable(true, true)
            tempFile.setExecutable(true, true)
            System.load(tempFile.absolutePath)
            LoadResult(loaded = true, errorMessage = null)
        } catch (copyErr: Throwable) {
            LoadResult(
                loaded = false,
                errorMessage = "System.load(${sourceFile.absolutePath}) failed (${originalError.message}); " +
                    "isolated temp copy load also failed (${copyErr.message})"
            )
        }
    }

    private fun isAlreadyLoadedInAnotherClassLoader(t: Throwable): Boolean {
        val msg = t.message?.lowercase() ?: return false
        return msg.contains("already loaded in another classloader")
    }

    private fun findLibraryInJavaLibraryPath(): File? {
        val mappedName = runCatching { System.mapLibraryName(LIBRARY_NAME) }.getOrNull()
        val candidateNames = buildList {
            if (!mappedName.isNullOrBlank()) add(mappedName)
            add("lib$LIBRARY_NAME.so")
            add("lib$LIBRARY_NAME.dylib")
            add("$LIBRARY_NAME.dll")
        }.distinct()
        val libraryPath = System.getProperty("java.library.path").orEmpty()
        if (libraryPath.isBlank()) return null
        return libraryPath
            .split(File.pathSeparator)
            .asSequence()
            .filter { it.isNotBlank() }
            .flatMap { dir -> candidateNames.asSequence().map { name -> File(dir, name) } }
            .firstOrNull { it.isFile }
    }

    @JvmStatic
    external fun nativeVersion(): String

    @JvmStatic
    external fun nativeEstimate(
        filenameUtf8: ByteArray,
        rawContent: ByteArray,
        modeCode: Int,
        compressionCode: Int
    ): LongArray

    @JvmStatic
    external fun nativePrepare(
        filenameUtf8: ByteArray,
        rawContent: ByteArray,
        modeCode: Int,
        compressionCode: Int,
        hasTransferId: Boolean,
        transferId: Long
    ): Long

    @JvmStatic
    external fun nativeGetDocumentMeta(handle: Long): ByteArray

    @JvmStatic
    external fun nativeRenderPageGray(
        handle: Long,
        pageIndex: Int,
        outPixels: ByteArray
    ): LongArray

    @JvmStatic
    external fun nativeEncodePageBytes(
        handle: Long,
        pageIndex: Int
    ): ByteArray

    @JvmStatic
    external fun nativeFree(handle: Long)
}

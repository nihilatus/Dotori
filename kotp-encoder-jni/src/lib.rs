//! Thin JNI bridge exposing the pure-Rust zero-dependency `kotp-encoder` crate
//! to Android (arm64-v8a / x86_64) and JVM/Robolectric unit tests.
//!
//! `kotp-encoder` itself remains 100% dependency-free (`std` only) for Kobo (`momoji`).

use std::panic::{catch_unwind, AssertUnwindSafe};
use std::ptr;
use std::sync::Mutex;

use jni::objects::{JByteArray, JClass};
use jni::sys::{jboolean, jbyte, jbyteArray, jint, jlong, jlongArray, jstring, JNI_TRUE};
use jni::JNIEnv;

use kotp_encoder::spec::{CellMode, DEFAULT_FLAGS};
use kotp_encoder::{
    prepare_document, CompressionMode, EncodeOptions, LazyEncodedDocument, CANVAS_BYTES,
    PIXEL_WHITE,
};

const PROTOCOL_EXCEPTION_CLASS: &str = "com/example/kotp/protocol/KotpProtocolException";
const DOC_META_BYTES: usize = 32;

const COMP_MODE_AUTO: jint = -1;
const COMP_MODE_RAW: jint = 0;
const COMP_MODE_DEFLATE: jint = 1;

struct RenderScratch {
    page_bytes: Vec<u8>,
    canvas: Vec<u8>,
}

struct NativeSession {
    doc: LazyEncodedDocument,
    scratch: Mutex<RenderScratch>,
}

impl NativeSession {
    fn new(doc: LazyEncodedDocument) -> Self {
        let avail = doc.cell_mode().available_bytes();
        Self {
            doc,
            scratch: Mutex::new(RenderScratch {
                page_bytes: Vec::with_capacity(avail),
                canvas: Vec::new(),
            }),
        }
    }
}

fn parse_cell_mode(mode_code: jint) -> Result<CellMode, String> {
    u8::try_from(mode_code)
        .ok()
        .and_then(CellMode::from_code)
        .ok_or_else(|| format!("無效的密度檔位：{}", mode_code))
}

fn parse_compression_mode(compression_code: jint) -> Result<CompressionMode, String> {
    match compression_code {
        COMP_MODE_AUTO => Ok(CompressionMode::Auto),
        COMP_MODE_RAW => Ok(CompressionMode::Raw),
        COMP_MODE_DEFLATE => Ok(CompressionMode::Deflate),
        other => Err(format!("Rust 編碼端不支援的壓縮策略代碼：{}", other)),
    }
}

fn encode_doc_meta(doc: &LazyEncodedDocument) -> [u8; DOC_META_BYTES] {
    let mut out = [0u8; DOC_META_BYTES];
    out[0..4].copy_from_slice(&(doc.raw_size() as u32).to_be_bytes());
    out[4..8].copy_from_slice(&(doc.inner_stream_size() as u32).to_be_bytes());
    out[8] = doc.compression_type().as_u8();
    out[9] = doc.cell_mode().code();
    out[10] = doc.total_pages() as u8;
    out[11] = DEFAULT_FLAGS;
    out[12..16].copy_from_slice(&doc.stream_crc32().to_be_bytes());
    out[16..24].copy_from_slice(&doc.transfer_id().to_be_bytes());
    out[24..32].copy_from_slice(&doc.sha256_prefix());
    out
}

#[inline]
fn bytes_as_jbytes(bytes: &[u8]) -> &[jbyte] {
    // SAFETY: `u8` and `jbyte` (`i8`) have identical size (1) and alignment (1),
    // and every bit pattern is valid for both types.
    unsafe { std::slice::from_raw_parts(bytes.as_ptr() as *const jbyte, bytes.len()) }
}

fn throw_protocol_exception(env: &mut JNIEnv<'_>, message: &str) {
    if !env.exception_check().unwrap_or(false) {
        let _ = env.throw_new(PROTOCOL_EXCEPTION_CLASS, message);
    }
}

unsafe fn borrow_session<'a>(handle: jlong) -> Result<&'a NativeSession, String> {
    if handle == 0 {
        return Err("原生 Rust 編碼工作階段尚未建立或已釋放".to_string());
    }
    Ok(&*(handle as *const NativeSession))
}

fn decode_filename(env: &mut JNIEnv<'_>, filename_utf8: JByteArray<'_>) -> Result<String, String> {
    let bytes = env
        .convert_byte_array(filename_utf8)
        .map_err(|e| format!("讀取檔名位元組失敗：{}", e))?;
    String::from_utf8(bytes).map_err(|e| format!("檔名非合法 UTF-8：{}", e))
}

#[no_mangle]
pub extern "system" fn Java_com_example_kotp_nativebridge_RustKotpJni_nativeVersion<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    let res = catch_unwind(AssertUnwindSafe(|| {
        env.new_string(env!("CARGO_PKG_VERSION"))
            .map(|s| s.into_raw())
            .map_err(|e| format!("建立版本字串失敗：{}", e))
    }));
    match res {
        Ok(Ok(ptr)) => ptr,
        Ok(Err(msg)) => {
            throw_protocol_exception(&mut env, &msg);
            ptr::null_mut()
        }
        Err(_) => {
            throw_protocol_exception(&mut env, "Rust JNI nativeVersion 發生未預期例外");
            ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_example_kotp_nativebridge_RustKotpJni_nativeEstimate<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    filename_utf8: JByteArray<'local>,
    raw_content: JByteArray<'local>,
    mode_code: jint,
    compression_code: jint,
) -> jlongArray {
    let res = catch_unwind(AssertUnwindSafe(|| -> Result<jlongArray, String> {
        let filename = decode_filename(&mut env, filename_utf8)?;
        let content = env
            .convert_byte_array(raw_content)
            .map_err(|e| format!("讀取內容位元組失敗：{}", e))?;
        let mode = parse_cell_mode(mode_code)?;
        let compression = parse_compression_mode(compression_code)?;

        let options = EncodeOptions::default()
            .with_cell_mode(mode)
            .with_compression(compression);
        let doc = prepare_document(&filename, &content, options).map_err(|e| e.to_string())?;

        let values: [jlong; 3] = [
            doc.inner_stream_size() as jlong,
            doc.total_pages() as jlong,
            doc.compression_type().as_u8() as jlong,
        ];
        let out = env
            .new_long_array(values.len() as i32)
            .map_err(|e| format!("配置回傳陣列失敗：{}", e))?;
        env.set_long_array_region(&out, 0, &values)
            .map_err(|e| format!("寫入回傳陣列失敗：{}", e))?;
        Ok(out.into_raw())
    }));

    match res {
        Ok(Ok(arr)) => arr,
        Ok(Err(msg)) => {
            throw_protocol_exception(&mut env, &msg);
            ptr::null_mut()
        }
        Err(_) => {
            throw_protocol_exception(&mut env, "Rust JNI nativeEstimate 發生未預期例外");
            ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_example_kotp_nativebridge_RustKotpJni_nativePrepare<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    filename_utf8: JByteArray<'local>,
    raw_content: JByteArray<'local>,
    mode_code: jint,
    compression_code: jint,
    has_transfer_id: jboolean,
    transfer_id: jlong,
) -> jlong {
    let res = catch_unwind(AssertUnwindSafe(|| -> Result<jlong, String> {
        let filename = decode_filename(&mut env, filename_utf8)?;
        let content = env
            .convert_byte_array(raw_content)
            .map_err(|e| format!("讀取內容位元組失敗：{}", e))?;
        let mode = parse_cell_mode(mode_code)?;
        let compression = parse_compression_mode(compression_code)?;

        let mut options = EncodeOptions::default()
            .with_cell_mode(mode)
            .with_compression(compression);
        if has_transfer_id == JNI_TRUE {
            options = options.with_transfer_id(transfer_id as u64);
        }

        let doc = prepare_document(&filename, &content, options).map_err(|e| e.to_string())?;
        let session = Box::new(NativeSession::new(doc));
        Ok(Box::into_raw(session) as jlong)
    }));

    match res {
        Ok(Ok(handle)) => handle,
        Ok(Err(msg)) => {
            throw_protocol_exception(&mut env, &msg);
            0
        }
        Err(_) => {
            throw_protocol_exception(&mut env, "Rust JNI nativePrepare 發生未預期例外");
            0
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_example_kotp_nativebridge_RustKotpJni_nativeGetDocumentMeta<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jbyteArray {
    let res = catch_unwind(AssertUnwindSafe(|| -> Result<jbyteArray, String> {
        let session = unsafe { borrow_session(handle)? };
        let meta = encode_doc_meta(&session.doc);
        let out = env
            .byte_array_from_slice(&meta)
            .map_err(|e| format!("建立摘要陣列失敗：{}", e))?;
        Ok(out.into_raw())
    }));

    match res {
        Ok(Ok(arr)) => arr,
        Ok(Err(msg)) => {
            throw_protocol_exception(&mut env, &msg);
            ptr::null_mut()
        }
        Err(_) => {
            throw_protocol_exception(&mut env, "Rust JNI nativeGetDocumentMeta 發生未預期例外");
            ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_example_kotp_nativebridge_RustKotpJni_nativeRenderPageGray<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    page_index: jint,
    out_pixels: JByteArray<'local>,
) -> jlongArray {
    let res = catch_unwind(AssertUnwindSafe(|| -> Result<jlongArray, String> {
        let session = unsafe { borrow_session(handle)? };
        let idx = usize::try_from(page_index)
            .map_err(|_| format!("頁碼不可為負數：{}", page_index))?;

        let out_len = env
            .get_array_length(&out_pixels)
            .map_err(|e| format!("查詢畫布陣列長度失敗：{}", e))? as usize;
        if out_len != CANVAS_BYTES {
            return Err(format!(
                "畫布緩衝區長度不符：實際 {} bytes，預期 {} bytes",
                out_len, CANVAS_BYTES
            ));
        }

        let mut scratch = session
            .scratch
            .lock()
            .map_err(|_| "原生畫布緩衝鎖定失敗".to_string())?;
        if scratch.canvas.len() != CANVAS_BYTES {
            scratch.canvas.resize(CANVAS_BYTES, PIXEL_WHITE);
        }

        let RenderScratch { page_bytes, canvas } = &mut *scratch;
        let meta = session
            .doc
            .render_page_into_with_scratch(idx, canvas, page_bytes)
            .map_err(|e| e.to_string())?;

        env.set_byte_array_region(&out_pixels, 0, bytes_as_jbytes(canvas))
            .map_err(|e| format!("寫回灰階像素失敗：{}", e))?;

        let values: [jlong; 2] = [meta.chunk_len as jlong, meta.header_crc32 as jlong];
        let out = env
            .new_long_array(values.len() as i32)
            .map_err(|e| format!("配置頁資訊陣列失敗：{}", e))?;
        env.set_long_array_region(&out, 0, &values)
            .map_err(|e| format!("寫入頁資訊陣列失敗：{}", e))?;
        Ok(out.into_raw())
    }));

    match res {
        Ok(Ok(arr)) => arr,
        Ok(Err(msg)) => {
            throw_protocol_exception(&mut env, &msg);
            ptr::null_mut()
        }
        Err(_) => {
            throw_protocol_exception(&mut env, "Rust JNI nativeRenderPageGray 發生未預期例外");
            ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_example_kotp_nativebridge_RustKotpJni_nativeEncodePageBytes<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    page_index: jint,
) -> jbyteArray {
    let res = catch_unwind(AssertUnwindSafe(|| -> Result<jbyteArray, String> {
        let session = unsafe { borrow_session(handle)? };
        let idx = usize::try_from(page_index)
            .map_err(|_| format!("頁碼不可為負數：{}", page_index))?;
        let (_meta, page_bytes) = session
            .doc
            .encode_page_bytes(idx)
            .map_err(|e| e.to_string())?;
        let out = env
            .byte_array_from_slice(&page_bytes)
            .map_err(|e| format!("建立 pageBytes 陣列失敗：{}", e))?;
        Ok(out.into_raw())
    }));

    match res {
        Ok(Ok(arr)) => arr,
        Ok(Err(msg)) => {
            throw_protocol_exception(&mut env, &msg);
            ptr::null_mut()
        }
        Err(_) => {
            throw_protocol_exception(&mut env, "Rust JNI nativeEncodePageBytes 發生未預期例外");
            ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_example_kotp_nativebridge_RustKotpJni_nativeFree<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    if handle != 0 {
        let _ = catch_unwind(AssertUnwindSafe(|| unsafe {
            drop(Box::from_raw(handle as *mut NativeSession));
        }));
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use kotp_encoder::encode_document;

    #[test]
    fn session_meta_and_reused_canvas_match_core_encoder() {
        let sample = "# KOTP Rust JNI Test\n繁體中文與 English 內容測試。\n".repeat(40);
        let tid: u64 = 0xCAFE_BABE_1234_5678;

        for mode_code in [0, 1, 2] {
            let mode = parse_cell_mode(mode_code).expect("valid mode");
            let comp = parse_compression_mode(COMP_MODE_AUTO).expect("valid compression");
            let options = EncodeOptions::default()
                .with_cell_mode(mode)
                .with_compression(comp)
                .with_transfer_id(tid);

            let expected = encode_document("jni_test.md", sample.as_bytes(), options)
                .expect("core encode");
            let doc = prepare_document("jni_test.md", sample.as_bytes(), options)
                .expect("prepare doc");
            let session = NativeSession::new(doc);

            let meta_bytes = encode_doc_meta(&session.doc);
            assert_eq!(
                u32::from_be_bytes(meta_bytes[0..4].try_into().unwrap()) as usize,
                expected.raw_size
            );
            assert_eq!(
                u32::from_be_bytes(meta_bytes[4..8].try_into().unwrap()) as usize,
                expected.inner_stream_size
            );
            assert_eq!(meta_bytes[8], expected.compression_type.as_u8());
            assert_eq!(meta_bytes[9], expected.cell_mode.code());
            assert_eq!(meta_bytes[10] as usize, expected.pages.len());
            assert_eq!(
                u32::from_be_bytes(meta_bytes[12..16].try_into().unwrap()),
                expected.stream_crc32
            );
            assert_eq!(
                u64::from_be_bytes(meta_bytes[16..24].try_into().unwrap()),
                expected.transfer_id
            );
            assert_eq!(&meta_bytes[24..32], &expected.sha256_prefix);

            let mut guard = session.scratch.lock().unwrap();
            guard.canvas.resize(CANVAS_BYTES, PIXEL_WHITE);
            let RenderScratch { page_bytes, canvas } = &mut *guard;

            for (idx, exp_page) in expected.pages.iter().enumerate() {
                let page_meta = session
                    .doc
                    .render_page_into_with_scratch(idx, canvas, page_bytes)
                    .expect("render page");
                assert_eq!(page_meta.chunk_len, exp_page.chunk_len);
                assert_eq!(page_meta.header_crc32, exp_page.header_crc32);
                assert_eq!(page_bytes.as_slice(), exp_page.page_bytes.as_slice());
                assert_eq!(canvas.as_slice(), exp_page.pixels.as_slice());
            }
        }
    }

    #[test]
    fn invalid_mode_and_compression_codes_return_clear_errors() {
        assert!(parse_cell_mode(-1).is_err());
        assert!(parse_cell_mode(3).is_err());
        assert!(parse_compression_mode(2).is_err());
        assert!(parse_compression_mode(99).is_err());
    }
}

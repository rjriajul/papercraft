//! Passwords: lock a copy with one (Protect PDF) or save a copy without it (Unlock PDF).
//!
//! PDFium can read encrypted files but not write them, so a new password goes on with lopdf, AES-256 (revision 6).

use std::collections::BTreeMap;
use std::ffi::{c_int, c_ulong, c_void};
use std::sync::Arc;

use lopdf::encryption::crypt_filters::{Aes256CryptFilter, CryptFilter};
use lopdf::{Document, EncryptionState, EncryptionVersion, Permissions};
use pdfium_render::prelude::*;

use crate::CoreError;
use crate::pdf::{PdfFile, ask, bad, engine_stopped};

/// A copy of `file` that opens only with `password`, as the bytes of a new PDF. The password also guards changing
/// it, and allows everything once the file is open. A file that already has a password gets the new one instead.
#[uniffi::export]
pub fn pdf_protect(file: Arc<PdfFile>, password: String) -> Result<Vec<u8>, CoreError> {
    if password.is_empty() {
        return Err(CoreError::BadFile("Type a password.".into()));
    }
    let mut doc = Document::load_mem(&plain_bytes(&file)?).map_err(cant_rewrite)?;
    lock(&mut doc, &password)?;
    save(&mut doc)
}

/// A copy of `file` that opens with no password, as the bytes of a new PDF.
#[uniffi::export]
pub fn pdf_unlock(file: Arc<PdfFile>) -> Result<Vec<u8>, CoreError> {
    if file.password.is_none() {
        return Err(CoreError::BadFile("This PDF doesn't have a password.".into()));
    }
    plain_bytes(&file)
}

/// fpdf_save.h: save without the file's encryption. pdfium-render's own save always passes no flags.
const FPDF_REMOVE_SECURITY: FPDF_DWORD = 3;

/// PDFium's `FPDF_FILEWRITE`, followed by the bytes it has written.
#[repr(C)]
struct Sink {
    write: FPDF_FILEWRITE,
    bytes: Vec<u8>,
}

unsafe extern "C" fn write_block(this: *mut FPDF_FILEWRITE, data: *const c_void, size: c_ulong) -> c_int {
    // `this` is the first field of a `Sink`, which PDFium hands back as it was given.
    let sink = unsafe { &mut *this.cast::<Sink>() };
    sink.bytes.extend_from_slice(unsafe { std::slice::from_raw_parts(data.cast::<u8>(), size as usize) });
    1
}

/// `file` as PDFium saves it, with no encryption: the same pages, links, bookmarks and forms, and no password.
pub(crate) fn plain_bytes(file: &PdfFile) -> Result<Vec<u8>, CoreError> {
    let (id, password) = (file.id, file.password.clone());
    ask(move |engine| {
        let bytes = engine.docs.get(&id).ok_or_else(engine_stopped)?.save_to_bytes().map_err(bad)?;
        // pdfium-render has no way to pass save flags, so this copy is opened and saved through PDFium's own calls.
        let lib = engine.pdfium.bindings();
        let doc = unsafe { lib.FPDF_LoadMemDocument64(&bytes, password.as_deref()) };
        if doc.is_null() {
            return Err(engine_stopped());
        }
        let mut sink = Sink { write: FPDF_FILEWRITE { version: 1, WriteBlock: Some(write_block) }, bytes: Vec::new() };
        let saved = unsafe { lib.FPDF_SaveAsCopy(doc, &mut sink.write, FPDF_REMOVE_SECURITY) };
        unsafe { lib.FPDF_CloseDocument(doc) };
        if !lib.is_true(saved) || sink.bytes.is_empty() {
            return Err(engine_stopped());
        }
        Ok(sink.bytes)
    })
}

/// Encrypts `doc`, which has no password, with AES-256: `password` opens it and is also its owner password.
pub(crate) fn lock(doc: &mut Document, password: &str) -> Result<(), CoreError> {
    let mut key = [0u8; 32];
    getrandom::fill(&mut key).map_err(|_| CoreError::BadFile("Papercraft couldn't make a key for the password.".into()))?;
    let aes: Arc<dyn CryptFilter> = Arc::new(Aes256CryptFilter);
    let state = EncryptionState::try_from(EncryptionVersion::V5 {
        encrypt_metadata: true,
        crypt_filters: BTreeMap::from([(b"StdCF".to_vec(), aes)]),
        file_encryption_key: &key,
        stream_filter: b"StdCF".to_vec(),
        string_filter: b"StdCF".to_vec(),
        owner_password: password,
        user_password: password,
        permissions: Permissions::all(),
    })
    // Revision 6 prepares passwords with SASLprep, which refuses a few kinds of characters, such as control characters.
    .map_err(|_| CoreError::BadFile("That password has characters a PDF password can't use.".into()))?;
    doc.encrypt(&state).map_err(cant_rewrite)
}

/// `doc` as the bytes of a PDF, with object and cross-reference streams (object streams only when unencrypted).
pub(crate) fn save(doc: &mut Document) -> Result<Vec<u8>, CoreError> {
    let mut out = Vec::new();
    doc.save_modern(&mut out).map_err(cant_rewrite)?;
    Ok(out)
}

pub(crate) fn cant_rewrite<E>(_: E) -> CoreError {
    CoreError::BadFile("Papercraft can't rewrite this PDF. It may be damaged.".into())
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;
    use lopdf::{Object, dictionary};

    pub(crate) fn fixture(name: &str) -> Vec<u8> {
        std::fs::read(format!("{}/tests/fixtures/pdf/{name}", env!("CARGO_MANIFEST_DIR"))).unwrap()
    }

    /// links.pdf with a bookmark to page 2 and a text field on page 1, so a test can check all three survive.
    pub(crate) fn with_bookmark_and_field() -> Vec<u8> {
        let mut doc = Document::load_mem(&fixture("links.pdf")).unwrap();
        let pages = doc.get_pages();
        let (first, second) = (pages[&1], pages[&2]);
        let outlines = doc.new_object_id();
        let item = doc.add_object(dictionary! {
            "Title" => Object::string_literal("Chapter two"),
            "Parent" => outlines,
            "Dest" => vec![second.into(), "Fit".into()],
        });
        doc.objects.insert(outlines, dictionary! { "Type" => "Outlines", "First" => item, "Last" => item, "Count" => 1 }.into());
        let field = doc.add_object(dictionary! {
            "Type" => "Annot", "Subtype" => "Widget", "FT" => "Tx", "T" => Object::string_literal("name"),
            "V" => Object::string_literal("Ada"), "Rect" => vec![72.into(), 500.into(), 300.into(), 524.into()], "P" => first,
        });
        let page = doc.get_dictionary_mut(first).unwrap();
        match page.get_mut(b"Annots") {
            Ok(Object::Array(annots)) => annots.push(field.into()),
            _ => page.set("Annots", vec![field.into()]),
        }
        let catalog = doc.catalog_mut().unwrap();
        catalog.set("Outlines", outlines);
        catalog.set("AcroForm", dictionary! { "Fields" => vec![field.into()] });
        let mut out = Vec::new();
        doc.save_to(&mut out).unwrap();
        out
    }

    /// The bookmark titles and form field names PDFium finds in `bytes`.
    pub(crate) fn bookmarks_and_fields(bytes: Vec<u8>, password: Option<&str>) -> (Vec<String>, Vec<String>) {
        let password = password.map(String::from);
        ask(move |engine| {
            let doc = engine.pdfium.load_pdf_from_byte_vec(bytes, password.as_deref()).map_err(bad)?;
            let marks = doc.bookmarks().iter().filter_map(|b| b.title()).collect();
            let page = doc.pages().first().map_err(bad)?;
            let fields = page.annotations().iter().filter_map(|a| a.as_form_field().and_then(|f| f.name())).collect();
            Ok((marks, fields))
        })
        .unwrap()
    }

    fn texts(pdf: &PdfFile) -> Vec<String> {
        (0..pdf.page_count()).map(|i| pdf.page_text(i).unwrap().unwrap()).collect()
    }

    #[test]
    fn protect_needs_the_password_and_keeps_everything() {
        let source = with_bookmark_and_field();
        let pdf = PdfFile::open(source.clone(), None).unwrap();
        for password in ["s3cret", "pässwörd ünïcode"] {
            let bytes = pdf_protect(pdf.clone(), password.into()).unwrap();
            assert!(matches!(PdfFile::open(bytes.clone(), None), Err(CoreError::PasswordRequired)));
            assert!(matches!(PdfFile::open(bytes.clone(), Some("wrong".into())), Err(CoreError::WrongPassword)));
            let locked = PdfFile::open(bytes.clone(), Some(password.into())).unwrap();
            assert_eq!(texts(&locked), texts(&pdf));
            assert_eq!(locked.page_links(0).unwrap().len(), 2);
            assert_eq!(bookmarks_and_fields(bytes.clone(), Some(password)), bookmarks_and_fields(source.clone(), None));
            assert!(String::from_utf8_lossy(&bytes).contains("/AESV3"), "AES-256");
        }
        assert_eq!(bookmarks_and_fields(source, None), (vec!["Chapter two".to_string()], vec!["name".to_string()]));
    }

    #[test]
    fn protect_replaces_an_existing_password() {
        let pdf = PdfFile::open(fixture("issue6010_1.pdf"), Some("abc".into())).unwrap();
        let bytes = pdf_protect(pdf, "new one".into()).unwrap();
        assert!(matches!(PdfFile::open(bytes.clone(), Some("abc".into())), Err(CoreError::WrongPassword)));
        let out = PdfFile::open(bytes, Some("new one".into())).unwrap();
        assert!(out.page_text(0).unwrap().unwrap().contains("Issue 6010"));
    }

    #[test]
    fn protect_refuses_an_empty_password() {
        let pdf = PdfFile::open(fixture("links.pdf"), None).unwrap();
        assert!(matches!(pdf_protect(pdf, String::new()), Err(CoreError::BadFile(_))));
    }

    #[test]
    fn unlock_saves_a_copy_with_no_password() {
        let pdf = PdfFile::open(fixture("issue6010_1.pdf"), Some("abc".into())).unwrap();
        let out = PdfFile::open(pdf_unlock(pdf.clone()).unwrap(), None).unwrap();
        assert_eq!(out.page_count(), 1);
        assert_eq!(texts(&out), texts(&pdf));

        // Round trip: protect, then unlock, and everything is still there.
        let source = with_bookmark_and_field();
        let locked = PdfFile::open(pdf_protect(PdfFile::open(source.clone(), None).unwrap(), "pw".into()).unwrap(), Some("pw".into())).unwrap();
        let bytes = pdf_unlock(locked).unwrap();
        let open = PdfFile::open(bytes.clone(), None).unwrap();
        assert_eq!(open.page_links(0).unwrap().len(), 2);
        assert_eq!(bookmarks_and_fields(bytes, None), bookmarks_and_fields(source, None));
    }

    #[test]
    fn unlock_refuses_a_file_with_no_password() {
        let pdf = PdfFile::open(fixture("links.pdf"), None).unwrap();
        assert!(matches!(pdf_unlock(pdf), Err(CoreError::BadFile(_))));
    }
}

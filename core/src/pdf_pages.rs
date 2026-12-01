//! Page tools: rotate, delete, reorder, merge and split, built from pages of open PDFs.

use std::sync::Arc;

use pdfium_render::prelude::*;

use crate::CoreError;
use crate::pdf::{PdfFile, ask, bad, engine_stopped};

/// One page of a new PDF: page `page` of `file`, turned `turns` quarter turns clockwise past its own rotation.
#[derive(uniffi::Record)]
pub struct PdfPageRef {
    pub file: Arc<PdfFile>,
    pub page: u32,
    pub turns: u32,
}

const TURNS: [PdfPageRenderRotation; 4] = [
    PdfPageRenderRotation::None,
    PdfPageRenderRotation::Degrees90,
    PdfPageRenderRotation::Degrees180,
    PdfPageRenderRotation::Degrees270,
];

/// The bytes of a new PDF made of `pages`, in order. The files they come from never change, so the viewer keeps
/// showing them. The new file has no password, and keeps each page's look and links but not forms or bookmarks.
#[uniffi::export]
pub fn pdf_from_pages(pages: Vec<PdfPageRef>) -> Result<Vec<u8>, CoreError> {
    if pages.is_empty() {
        return Err(CoreError::BadFile("A PDF needs at least one page.".into()));
    }
    if pages.iter().any(|p| p.page >= p.file.page_count()) {
        return Err(CoreError::BadFile("One of the pages isn't in its file any more.".into()));
    }
    // `pages` keeps every file open until the engine is done with them.
    let wanted: Vec<(u64, u32, u32)> = pages.iter().map(|p| (p.file.id, p.page, p.turns % 4)).collect();
    ask(move |engine| {
        let mut out = engine.pdfium.create_new_pdf().map_err(bad)?;
        // Each import copies the fonts and images its pages use, so neighbouring pages of one file go in together.
        for run in wanted.chunk_by(|a, b| a.0 == b.0) {
            let source = engine.docs.get(&run[0].0).ok_or_else(engine_stopped)?;
            let numbers = run.iter().map(|p| (p.1 + 1).to_string()).collect::<Vec<_>>().join(",");
            let at = out.pages().len();
            out.pages_mut().copy_pages_from_document(source, &numbers, at).map_err(bad)?;
        }
        for (i, &(_, _, turns)) in wanted.iter().enumerate() {
            if turns == 0 {
                continue;
            }
            let mut page = out.pages().get(i as PdfPageIndex).map_err(bad)?;
            let own = TURNS.iter().position(|&r| r == page.rotation().unwrap_or(PdfPageRenderRotation::None)).unwrap_or(0);
            page.set_rotation(TURNS[(own + turns as usize) % 4]);
        }
        out.save_to_bytes().map_err(bad)
    })
}

#[cfg(test)]
mod tests {
    use super::{PdfPageRef, pdf_from_pages};
    use crate::CoreError;
    use crate::pdf::PdfFile;
    use std::sync::Arc;

    fn open(name: &str, password: Option<&str>) -> Arc<PdfFile> {
        let bytes = std::fs::read(format!("{}/tests/fixtures/pdf/{name}", env!("CARGO_MANIFEST_DIR"))).unwrap();
        PdfFile::open(bytes, password.map(String::from)).unwrap()
    }

    fn pages(file: &Arc<PdfFile>, list: &[(u32, u32)]) -> Vec<PdfPageRef> {
        list.iter().map(|&(page, turns)| PdfPageRef { file: file.clone(), page, turns }).collect()
    }

    fn text(pdf: &PdfFile, page: u32) -> String {
        pdf.page_text(page).unwrap().unwrap()
    }

    #[test]
    fn reorders_and_deletes_without_touching_the_source() {
        let src = open("tracemonkey.pdf", None);
        let out = PdfFile::open(pdf_from_pages(pages(&src, &[(2, 0), (0, 0), (13, 0)])).unwrap(), None).unwrap();
        assert_eq!(out.page_count(), 3);
        assert_eq!(text(&out, 0), text(&src, 2));
        assert_eq!(text(&out, 1), text(&src, 0));
        assert_eq!(text(&out, 2), text(&src, 13));
        assert_eq!(src.page_count(), 14);
    }

    #[test]
    fn rotates_on_top_of_the_page_rotation() {
        let src = open("tracemonkey.pdf", None);
        let size = src.page_size(0).unwrap();
        let once = PdfFile::open(pdf_from_pages(pages(&src, &[(0, 1), (0, 4), (0, 2)])).unwrap(), None).unwrap();
        let turned = once.page_size(0).unwrap();
        assert_eq!((turned.width, turned.height), (size.height, size.width));
        let straight = once.page_size(1).unwrap();
        assert_eq!((straight.width, straight.height), (size.width, size.height));
        // A page already turned once, turned three more times, is upright again.
        let again = PdfFile::open(pdf_from_pages(pages(&once, &[(0, 3)])).unwrap(), None).unwrap();
        let back = again.page_size(0).unwrap();
        assert_eq!((back.width, back.height), (size.width, size.height));
        assert_eq!(src.page_size(0).unwrap().width, size.width, "the source keeps its rotation");
    }

    #[test]
    fn joins_pages_of_several_files_including_locked_ones() {
        let a = open("tracemonkey.pdf", None);
        let b = open("links.pdf", None);
        let locked = open("issue6010_1.pdf", Some("abc"));
        let mut list = pages(&a, &[(0, 0)]);
        list.extend(pages(&b, &[(1, 0), (0, 0)]));
        list.extend(pages(&locked, &[(0, 0)]));
        list.extend(pages(&a, &[(1, 0)]));
        let out = PdfFile::open(pdf_from_pages(list).unwrap(), None).unwrap();
        assert_eq!(out.page_count(), 5);
        assert!(text(&out, 0).contains("Trace-based"));
        assert_eq!(out.page_links(2).unwrap().len(), 2, "links come along");
        assert!(text(&out, 3).contains("Issue 6010"), "the copy of a locked page opens without a password");
        assert_eq!(text(&out, 4), text(&a, 1));
    }

    #[test]
    fn refuses_no_pages_and_missing_pages() {
        assert!(matches!(pdf_from_pages(Vec::new()), Err(CoreError::BadFile(_))));
        let src = open("links.pdf", None);
        assert!(matches!(pdf_from_pages(pages(&src, &[(2, 0)])), Err(CoreError::BadFile(_))));
    }
}

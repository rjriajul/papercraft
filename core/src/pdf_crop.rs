//! Crop: cut margins off pages by setting their crop box.

use std::sync::Arc;

use pdfium_render::prelude::*;

use crate::CoreError;
use crate::pdf::{PdfFile, bad};

/// How much to cut off each side, as a share (0 to 1) of the page's width or height as shown (/Rotate applied).
#[derive(Clone, Copy, uniffi::Record)]
pub struct CropMargins {
    pub left: f32,
    pub top: f32,
    pub right: f32,
    pub bottom: f32,
}

/// A copy of `file` with `margins` cut off page `page`, or off every page when `page` is `None`, as the bytes of a
/// new PDF. Each page loses the same share of its own size, so pages of different sizes all crop alike.
#[uniffi::export]
pub fn pdf_crop(file: Arc<PdfFile>, page: Option<u32>, margins: CropMargins) -> Result<Vec<u8>, CoreError> {
    let m = [margins.left, margins.top, margins.right, margins.bottom];
    if m.iter().any(|v| !(0.0..1.0).contains(v)) || margins.left + margins.right >= 0.99 || margins.top + margins.bottom >= 0.99 {
        return Err(CoreError::BadFile("The crop would leave almost nothing of the page.".into()));
    }
    if page.is_some_and(|p| p >= file.page_count()) {
        return Err(CoreError::BadFile("That page isn't in the file any more.".into()));
    }
    file.edit_copy(move |doc| {
        let pages = match page {
            Some(p) => p as PdfPageIndex..p as PdfPageIndex + 1,
            None => 0..doc.pages().len(),
        };
        for index in pages {
            crop_page(&mut doc.pages().get(index).map_err(bad)?, margins)?;
        }
        Ok(())
    })
}

fn crop_page(page: &mut PdfPage, m: CropMargins) -> Result<(), CoreError> {
    // The shown area: the crop box clipped to the media box, wherever either starts.
    let area = page.boundaries().bounding().map_err(bad)?.bounds;
    // /Rotate turns the page clockwise for showing, so each shown side is a different side of the page itself.
    let (left, top, right, bottom) = match page.rotation().map_err(bad)? {
        PdfPageRenderRotation::None => (m.left, m.top, m.right, m.bottom),
        PdfPageRenderRotation::Degrees90 => (m.top, m.right, m.bottom, m.left),
        PdfPageRenderRotation::Degrees180 => (m.right, m.bottom, m.left, m.top),
        PdfPageRenderRotation::Degrees270 => (m.bottom, m.left, m.top, m.right),
    };
    let (w, h) = (area.width().value, area.height().value);
    let crop = PdfRect::new_from_values(
        area.bottom().value + bottom * h,
        area.left().value + left * w,
        area.top().value - top * h,
        area.right().value - right * w,
    );
    page.boundaries_mut().set_crop(crop).map_err(bad)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::pdf::{PdfPageSize, ask, engine_stopped};

    fn fixture(name: &str) -> Vec<u8> {
        std::fs::read(format!("{}/tests/fixtures/pdf/{name}", env!("CARGO_MANIFEST_DIR"))).unwrap()
    }

    const CUT: CropMargins = CropMargins { left: 0.3, top: 0.1, right: 0.05, bottom: 0.2 };

    /// tracemonkey.pdf page 1, turned and boxed by `change`.
    fn page_one(change: impl for<'a> FnOnce(&mut PdfPage<'a>) -> Result<(), CoreError> + Send + 'static) -> Arc<PdfFile> {
        let pdf = PdfFile::open(fixture("tracemonkey.pdf"), None).unwrap();
        let bytes = pdf.edit_copy(move |doc| change(&mut doc.pages().get(0).map_err(bad)?)).unwrap();
        PdfFile::open(bytes, None).unwrap()
    }

    /// The title's box on page 1 as shown.
    fn title(pdf: &PdfFile) -> (f32, f32) {
        let b = &pdf.search_page(0, "Trace-based".into()).unwrap()[0].boxes[0];
        (b.left, b.top)
    }

    /// Page 1's crop box in page space: left, bottom, right, top.
    fn crop_box(pdf: &PdfFile) -> [f32; 4] {
        let id = pdf.id;
        ask(move |engine| {
            let page = engine.docs.get(&id).ok_or_else(engine_stopped)?.pages().get(0).map_err(bad)?;
            let r = page.boundaries().crop().map_err(bad)?.bounds;
            Ok([r.left().value, r.bottom().value, r.right().value, r.top().value])
        })
        .unwrap()
    }

    fn close(a: f32, b: f32) -> bool {
        (a - b).abs() < 0.5
    }

    /// Checks that `out` is page 1 of `src` with [`CUT`] taken off as shown: its new size, and the title moved by
    /// exactly the cut-off left and top, so the kept area is the one drawn.
    fn assert_cut(src: &PdfFile, out: &PdfFile) {
        let PdfPageSize { width, height } = src.page_size(0).unwrap();
        let size = out.page_size(0).unwrap();
        assert!(close(size.width, width * 0.65) && close(size.height, height * 0.7), "{:?}", (size.width, size.height));
        let ((x0, y0), (x1, y1)) = (title(src), title(out));
        assert!(close(x1, x0 - width * 0.3) && close(y1, y0 - height * 0.1), "{:?}", (x0, y0, x1, y1));
    }

    #[test]
    fn crops_upright_and_rotated_pages_as_shown() {
        for rotation in [
            PdfPageRenderRotation::None,
            PdfPageRenderRotation::Degrees90,
            PdfPageRenderRotation::Degrees180,
            PdfPageRenderRotation::Degrees270,
        ] {
            let src = page_one(move |page| {
                page.set_rotation(rotation);
                Ok(())
            });
            let out = PdfFile::open(pdf_crop(src.clone(), Some(0), CUT).unwrap(), None).unwrap();
            assert_cut(&src, &out);
            if rotation == PdfPageRenderRotation::None {
                // 612 x 792 points: 30% off the left, 10% off the top, 5% off the right, 20% off the bottom.
                let [l, b, r, t] = crop_box(&out);
                assert!(close(l, 183.6) && close(b, 158.4) && close(r, 581.4) && close(t, 712.8), "{:?}", (l, b, r, t));
            }
        }
    }

    #[test]
    fn crops_inside_an_existing_crop_box_or_an_offset_media_box() {
        let boxed = page_one(|page| page.boundaries_mut().set_crop(PdfRect::new_from_values(50.0, 100.0, 750.0, 500.0)).map_err(bad));
        let out = PdfFile::open(pdf_crop(boxed.clone(), None, CUT).unwrap(), None).unwrap();
        assert_cut(&boxed, &out);
        // The old crop box is 400 x 700 at (100, 50).
        let [l, b, r, t] = crop_box(&out);
        assert!(close(l, 220.0) && close(b, 190.0) && close(r, 480.0) && close(t, 680.0), "{:?}", (l, b, r, t));

        let moved = page_one(|page| {
            page.set_rotation(PdfPageRenderRotation::Degrees90);
            page.boundaries_mut().set_media(PdfRect::new_from_values(-100.0, -50.0, 692.0, 562.0)).map_err(bad)
        });
        let out = PdfFile::open(pdf_crop(moved.clone(), Some(0), CUT).unwrap(), None).unwrap();
        assert_cut(&moved, &out);
    }

    #[test]
    fn this_page_leaves_the_others_alone() {
        let pdf = PdfFile::open(fixture("tracemonkey.pdf"), None).unwrap();
        let one = PdfFile::open(pdf_crop(pdf.clone(), Some(1), CUT).unwrap(), None).unwrap();
        let all = PdfFile::open(pdf_crop(pdf.clone(), None, CUT).unwrap(), None).unwrap();
        let (full, cut) = (pdf.page_size(0).unwrap().width, pdf.page_size(0).unwrap().width * 0.65);
        assert!(close(one.page_size(0).unwrap().width, full) && close(one.page_size(1).unwrap().width, cut));
        assert!((0..14).all(|i| close(all.page_size(i).unwrap().width, cut)));
        assert!(close(pdf.page_size(1).unwrap().width, full), "the open file is untouched");
    }

    #[test]
    fn refuses_crops_that_leave_nothing() {
        let pdf = PdfFile::open(fixture("links.pdf"), None).unwrap();
        for m in [
            CropMargins { left: 0.5, top: 0.0, right: 0.5, bottom: 0.0 },
            CropMargins { left: -0.1, top: 0.0, right: 0.0, bottom: 0.0 },
            CropMargins { left: f32::NAN, top: 0.0, right: 0.0, bottom: 0.0 },
        ] {
            assert!(matches!(pdf_crop(pdf.clone(), None, m), Err(CoreError::BadFile(_))));
        }
        assert!(matches!(pdf_crop(pdf, Some(2), CUT), Err(CoreError::BadFile(_))));
    }
}

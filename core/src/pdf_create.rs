//! New PDFs from photos.

use std::io::Cursor;

use pdfium_render::prelude::*;

use crate::CoreError;
use crate::pdf::{ask, bad};

/// One photo for [`pdf_from_jpegs`]: JPEG bytes, already upright, and their pixel size.
#[derive(uniffi::Record)]
pub struct JpegPage {
    pub jpeg: Vec<u8>,
    pub width: u32,
    pub height: u32,
}

/// The paper each photo goes on.
#[derive(uniffi::Enum)]
pub enum PhotoPageSize {
    /// A page the photo's shape, its long side as long as A4's.
    Fit,
    A4,
    Letter,
}

const A4: (f32, f32) = (595.0, 842.0);
const LETTER: (f32, f32) = (612.0, 792.0);
/// White space around a photo on A4 or Letter: half an inch.
const MARGIN: f32 = 36.0;

/// Page size and the photo's box on it (left, bottom, width, height), in points.
fn layout(size: &PhotoPageSize, width: u32, height: u32) -> ((f32, f32), (f32, f32, f32, f32)) {
    let (w, h) = (width as f32, height as f32);
    let paper = match size {
        PhotoPageSize::Fit => {
            let k = A4.1 / w.max(h);
            return ((w * k, h * k), (0.0, 0.0, w * k, h * k));
        }
        PhotoPageSize::A4 => A4,
        PhotoPageSize::Letter => LETTER,
    };
    // Landscape photos go on landscape paper.
    let (pw, ph) = if w > h { (paper.1, paper.0) } else { paper };
    let k = ((pw - 2.0 * MARGIN) / w).min((ph - 2.0 * MARGIN) / h);
    ((pw, ph), ((pw - w * k) / 2.0, (ph - h * k) / 2.0, w * k, h * k))
}

/// A new PDF with one photo per page, in order. The JPEGs are embedded as they are, not decoded and re-encoded.
// Limit: every photo crosses the FFI at once (about 1 MB each at 2400 px); add pages one call at a time if hundreds
// of photos run out of memory.
#[uniffi::export]
pub fn pdf_from_jpegs(pages: Vec<JpegPage>, size: PhotoPageSize) -> Result<Vec<u8>, CoreError> {
    if pages.is_empty() {
        return Err(CoreError::BadFile("Pick at least one photo.".into()));
    }
    // PDFium takes any bytes here and draws nothing for them, so check for a JPEG's start-of-image marker.
    if pages.iter().any(|p| p.width == 0 || p.height == 0 || !p.jpeg.starts_with(&[0xFF, 0xD8])) {
        return Err(CoreError::BadFile("One of the photos couldn't be read.".into()));
    }
    ask(move |engine| {
        let mut doc = engine.pdfium.create_new_pdf().map_err(bad)?;
        for p in pages {
            let ((pw, ph), (x, y, w, h)) = layout(&size, p.width, p.height);
            let mut image = PdfPageImageObject::new_from_jpeg_reader(&doc, Cursor::new(p.jpeg)).map_err(bad)?;
            image.scale(w, h).map_err(bad)?;
            image.translate(PdfPoints::new(x), PdfPoints::new(y)).map_err(bad)?;
            let mut page = doc.pages_mut().create_page_at_end(PdfPagePaperSize::new_custom(PdfPoints::new(pw), PdfPoints::new(ph))).map_err(bad)?;
            page.objects_mut().add_image_object(image).map_err(bad)?;
        }
        doc.save_to_bytes().map_err(bad)
    })
}

#[cfg(test)]
mod tests {
    use super::{JpegPage, PhotoPageSize, layout, pdf_from_jpegs};
    use crate::pdf::PdfFile;

    // photo.jpg: 60 x 40 px, made for these tests: red left half, blue right half.
    fn photo() -> JpegPage {
        let jpeg = std::fs::read(format!("{}/tests/fixtures/pdf/photo.jpg", env!("CARGO_MANIFEST_DIR"))).unwrap();
        JpegPage { jpeg, width: 60, height: 40 }
    }

    #[test]
    fn one_page_per_photo_in_the_chosen_size() {
        let bytes = pdf_from_jpegs(vec![photo(), photo()], PhotoPageSize::A4).unwrap();
        let pdf = PdfFile::open(bytes, None).unwrap();
        assert_eq!(pdf.page_count(), 2);
        let size = pdf.page_size(0).unwrap();
        assert_eq!((size.width.round(), size.height.round()), (842.0, 595.0), "a wide photo goes on landscape A4");

        let img = pdf.render(0, 842).unwrap().unwrap();
        let px = |x: u32, y: u32| &img.pixels[((y * img.width + x) * 4) as usize..][..3];
        let (cx, cy) = (img.width / 2, img.height / 2);
        assert!(px(cx - 100, cy)[0] > 200 && px(cx - 100, cy)[2] < 80, "red on the left: {:?}", px(cx - 100, cy));
        assert!(px(cx + 100, cy)[2] > 200 && px(cx + 100, cy)[0] < 80, "blue on the right: {:?}", px(cx + 100, cy));
        assert_eq!(px(5, 5), [255, 255, 255], "a white margin");

        let fit = PdfFile::open(pdf_from_jpegs(vec![photo()], PhotoPageSize::Fit).unwrap(), None).unwrap();
        let size = fit.page_size(0).unwrap();
        assert_eq!((size.width.round(), size.height.round()), (842.0, 561.0));
    }

    #[test]
    fn letter_fits_inside_the_margins() {
        let ((pw, ph), (x, y, w, h)) = layout(&PhotoPageSize::Letter, 1000, 4000);
        assert_eq!((pw, ph), (612.0, 792.0));
        assert_eq!((y, h), (36.0, 720.0));
        assert_eq!((x, w), (216.0, 180.0));
    }

    #[test]
    fn bad_input_is_an_error() {
        assert!(pdf_from_jpegs(vec![], PhotoPageSize::A4).is_err());
        assert!(pdf_from_jpegs(vec![JpegPage { jpeg: b"nope".to_vec(), width: 1, height: 1 }], PhotoPageSize::A4).is_err());
    }
}

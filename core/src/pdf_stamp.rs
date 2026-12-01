//! Page numbers and a watermark stamped on every page of a copy.

use std::sync::Arc;

use pdfium_render::prelude::*;

use crate::CoreError;
use crate::pdf::{PdfFile, ask, bad, engine_stopped};
use crate::tiff::RgbaImage;

#[derive(uniffi::Enum)]
pub enum NumberPosition {
    BottomCenter,
    BottomRight,
    TopRight,
}

/// Page numbers: "3", or "Page 3 of 12" with [`PageNumbers::with_total`]. [`PageNumbers::size`] is in points.
#[derive(uniffi::Record)]
pub struct PageNumbers {
    pub position: NumberPosition,
    pub with_total: bool,
    pub size: f32,
}

/// Light gray text across the middle of each page, corner to corner; [`Watermark::opacity`] runs 0 to 1.
#[derive(uniffi::Record)]
pub struct Watermark {
    pub text: String,
    pub opacity: f32,
}

#[derive(uniffi::Record)]
pub struct PdfStamp {
    pub numbers: Option<PageNumbers>,
    pub watermark: Option<Watermark>,
}

/// Distance of page numbers from the edges of the page, in points.
const MARGIN: f32 = 30.0;
/// Helvetica's capital height, as a share of the font size.
const CAP_HEIGHT: f32 = 0.72;

/// A copy of `file` with `stamp` on every page, as the bytes of a new PDF. The open file doesn't change.
#[uniffi::export]
pub fn pdf_stamp(file: Arc<PdfFile>, stamp: PdfStamp) -> Result<Vec<u8>, CoreError> {
    check(&stamp)?;
    file.edit_copy(move |doc| {
        let total = doc.pages().len();
        stamp_pages(doc, total, &stamp)
    })
}

/// The first page of `file` with `stamp` on it, drawn `width` pixels wide: exactly what [`pdf_stamp`] makes.
#[uniffi::export]
pub fn pdf_stamp_preview(file: Arc<PdfFile>, stamp: PdfStamp, width: u32) -> Result<RgbaImage, CoreError> {
    check(&stamp)?;
    let id = file.id;
    // Only the first page goes into the copy, so a preview stays quick on a long file.
    let bytes = ask(move |engine| {
        let source = engine.docs.get(&id).ok_or_else(engine_stopped)?;
        let total = source.pages().len();
        let mut doc = engine.pdfium.create_new_pdf().map_err(bad)?;
        doc.pages_mut().copy_page_from_document(source, 0, 0).map_err(bad)?;
        stamp_pages(&mut doc, total, &stamp)?;
        doc.save_to_bytes().map_err(bad)
    })?;
    PdfFile::open(bytes, None)?.render(0, width)?.ok_or_else(engine_stopped)
}

/// The built-in fonts draw Latin-1 only; anything else would come out as wrong letters.
fn check(stamp: &PdfStamp) -> Result<(), CoreError> {
    let Some(w) = &stamp.watermark else { return Ok(()) };
    match w.text.chars().find(|&c| !matches!(c, ' '..='~' | '\u{a0}'..='\u{ff}')) {
        Some(c) => Err(CoreError::BadFile(format!(
            "The watermark can't use \"{c}\". It can use English and Western European letters, digits and punctuation."
        ))),
        None => Ok(()),
    }
}

/// Stamps every page of `doc`, numbering them 1 to `doc`'s page count, out of `total`.
fn stamp_pages(doc: &mut PdfDocument, total: PdfPageIndex, stamp: &PdfStamp) -> Result<(), CoreError> {
    let font = doc.fonts_mut().helvetica();
    for index in 0..doc.pages().len() {
        let mut page = doc.pages().get(index).map_err(bad)?;
        let frame = Frame::of(&page)?;
        if let Some(n) = &stamp.numbers {
            let label = if n.with_total { format!("Page {} of {total}", index + 1) } else { (index + 1).to_string() };
            let mut text = PdfPageTextObject::new(doc, label, font, PdfPoints::new(n.size)).map_err(bad)?;
            text.set_fill_color(PdfColor::BLACK).map_err(bad)?;
            let width = text.width().map_err(bad)?.value;
            let (u, v) = match n.position {
                NumberPosition::BottomCenter => ((frame.width - width) / 2.0, MARGIN),
                NumberPosition::BottomRight => (frame.width - MARGIN - width, MARGIN),
                NumberPosition::TopRight => (frame.width - MARGIN - width, frame.height - MARGIN - n.size * CAP_HEIGHT),
            };
            frame.place(&mut text, u, v, 0.0)?;
            page.objects_mut().add_text_object(text).map_err(bad)?;
        }
        if let Some(w) = stamp.watermark.as_ref().filter(|w| !w.text.trim().is_empty()) {
            let alpha = (w.opacity.clamp(0.0, 1.0) * 255.0).round() as u8;
            let mut text = PdfPageTextObject::new(doc, w.text.trim(), font, PdfPoints::new(100.0)).map_err(bad)?;
            text.set_fill_color(PdfColor::new(150, 150, 150, alpha)).map_err(bad)?;
            let b = text.bounds().map_err(bad)?;
            // Centred on the page, 70% as long as the diagonal, letters no taller than a quarter of the short side.
            let diagonal = frame.width.hypot(frame.height);
            let scale = (0.7 * diagonal / b.width().value).min(frame.width.min(frame.height) / 4.0 / b.height().value);
            text.translate(-(b.left() + b.right()) / 2.0, -(b.bottom() + b.top()) / 2.0).map_err(bad)?;
            text.scale(scale, scale).map_err(bad)?;
            let angle = frame.height.atan2(frame.width).to_degrees();
            frame.place(&mut text, frame.width / 2.0, frame.height / 2.0, angle)?;
            page.objects_mut().add_text_object(text).map_err(bad)?;
        }
    }
    Ok(())
}

/// A page as it is shown: rotated by its /Rotate and cut to its crop box.
struct Frame {
    /// The shown area in page space.
    area: PdfRect,
    rotation: PdfPageRenderRotation,
    width: f32,
    height: f32,
}

impl Frame {
    fn of(page: &PdfPage) -> Result<Self, CoreError> {
        // PDFium's "bounding box" is the crop box clipped to the media box: the part of the page that is shown.
        let area = page.boundaries().bounding().map_err(bad)?.bounds;
        let rotation = page.rotation().map_err(bad)?;
        let (w, h) = (area.width().value, area.height().value);
        let (width, height) = match rotation {
            PdfPageRenderRotation::Degrees90 | PdfPageRenderRotation::Degrees270 => (h, w),
            _ => (w, h),
        };
        Ok(Self { area, rotation, width, height })
    }

    /// Moves `text`, drawn at the origin, to `u`, `v` points from the bottom-left of the page as shown, turned
    /// `degrees` counter-clockwise as shown.
    fn place(&self, text: &mut PdfPageTextObject, u: f32, v: f32, degrees: f32) -> Result<(), CoreError> {
        let (left, bottom, right, top) = (self.area.left().value, self.area.bottom().value, self.area.right().value, self.area.top().value);
        // /Rotate turns the page clockwise for showing, so the text turns the other way to stay upright.
        let (x, y, turn) = match self.rotation {
            PdfPageRenderRotation::None => (left + u, bottom + v, 0.0),
            PdfPageRenderRotation::Degrees90 => (right - v, bottom + u, 90.0),
            PdfPageRenderRotation::Degrees180 => (right - u, top - v, 180.0),
            PdfPageRenderRotation::Degrees270 => (left + v, top - u, 270.0),
        };
        text.rotate_counter_clockwise_degrees(degrees + turn).map_err(bad)?;
        text.translate(PdfPoints::new(x), PdfPoints::new(y)).map_err(bad)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn fixture(name: &str) -> Vec<u8> {
        std::fs::read(format!("{}/tests/fixtures/pdf/{name}", env!("CARGO_MANIFEST_DIR"))).unwrap()
    }

    fn numbers(position: NumberPosition, with_total: bool) -> PdfStamp {
        PdfStamp { numbers: Some(PageNumbers { position, with_total, size: 10.0 }), watermark: None }
    }

    #[test]
    fn numbers_every_page() {
        let pdf = PdfFile::open(fixture("tracemonkey.pdf"), None).unwrap();
        let out = PdfFile::open(pdf_stamp(pdf.clone(), numbers(NumberPosition::BottomCenter, true)).unwrap(), None).unwrap();
        assert_eq!(out.page_count(), 14);
        for i in [0, 13] {
            assert!(out.page_text(i).unwrap().unwrap().contains(&format!("Page {} of 14", i + 1)));
        }
        let size = out.page_size(13).unwrap();
        let b = &out.search_page(13, "Page 14 of 14".into()).unwrap()[0].boxes[0];
        assert!(b.bottom > size.height - 40.0 && b.top > size.height - 50.0, "at the bottom: {:?}", (b.top, b.bottom));
        assert!(((b.left + b.right) / 2.0 - size.width / 2.0).abs() < 2.0, "centred: {:?}", (b.left, b.right));
        assert!(!pdf.page_text(0).unwrap().unwrap().contains("Page 1 of 14"), "the open file is untouched");
    }

    /// Each /Rotate, with a crop box away from the origin: the number lands at the shown top right.
    #[test]
    fn rotated_and_cropped_pages_get_numbers_where_they_are_shown() {
        for rotation in [PdfPageRenderRotation::Degrees90, PdfPageRenderRotation::Degrees180, PdfPageRenderRotation::Degrees270] {
            let pdf = PdfFile::open(fixture("tracemonkey.pdf"), None).unwrap();
            let turned = pdf
                .edit_copy(move |doc| {
                    let mut page = doc.pages().get(0).map_err(bad)?;
                    page.set_rotation(rotation);
                    page.boundaries_mut().set_crop(PdfRect::new_from_values(100.0, 50.0, 700.0, 500.0)).map_err(bad)
                })
                .unwrap();
            let turned = PdfFile::open(turned, None).unwrap();
            let out = PdfFile::open(pdf_stamp(turned, numbers(NumberPosition::TopRight, false)).unwrap(), None).unwrap();
            let size = out.page_size(0).unwrap();
            let hit = out.search_page(0, "1".into()).unwrap().into_iter().map(|h| h.boxes.into_iter().next().unwrap()).find(|b| {
                b.right > size.width - 40.0 && b.top < 45.0
            });
            let b = hit.unwrap_or_else(|| panic!("a 1 at the top right with {rotation:?}"));
            assert!(b.bottom - b.top > b.right - b.left, "upright, not on its side, with {rotation:?}");
        }
    }

    #[test]
    fn watermark_is_drawn_faintly() {
        let pdf = PdfFile::open(fixture("links.pdf"), None).unwrap();
        let stamp = PdfStamp { numbers: None, watermark: Some(Watermark { text: "DRAFT".into(), opacity: 0.3 }) };
        let out = PdfFile::open(pdf_stamp(pdf.clone(), stamp).unwrap(), None).unwrap();
        assert!(out.page_text(0).unwrap().unwrap().contains("DRAFT"));
        let img = out.render(0, 400).unwrap().unwrap();
        let marked: Vec<_> = img.pixels.chunks_exact(4).filter(|px| px[0] < 250).collect();
        assert!(marked.len() > 1000, "the watermark covers part of the page");
        assert!(marked.iter().filter(|px| px[0] > 180).count() > marked.len() / 2, "and is light");

        let preview = pdf_stamp_preview(pdf, PdfStamp { numbers: None, watermark: Some(Watermark { text: "DRAFT".into(), opacity: 0.3 }) }, 400).unwrap();
        assert_eq!(preview.pixels, img.pixels, "the preview is the real output");
    }

    #[test]
    fn locked_files_stay_locked() {
        let pdf = PdfFile::open(fixture("issue6010_1.pdf"), Some("abc".into())).unwrap();
        let bytes = pdf_stamp(pdf.clone(), numbers(NumberPosition::BottomRight, false)).unwrap();
        assert!(matches!(PdfFile::open(bytes.clone(), None), Err(CoreError::PasswordRequired)));
        assert!(PdfFile::open(bytes, Some("abc".into())).unwrap().page_text(0).unwrap().unwrap().contains('1'));
        assert!(pdf_stamp_preview(pdf, numbers(NumberPosition::BottomRight, false), 200).is_ok());
    }

    #[test]
    fn text_the_font_cannot_draw_is_an_error() {
        let pdf = PdfFile::open(fixture("links.pdf"), None).unwrap();
        let stamp = |text: &str| PdfStamp { numbers: None, watermark: Some(Watermark { text: text.into(), opacity: 0.5 }) };
        assert!(pdf_stamp(pdf.clone(), stamp("Entwurf für Café")).is_ok());
        for text in ["草稿", "Черновик", "tab\there"] {
            let Err(CoreError::BadFile(why)) = pdf_stamp(pdf.clone(), stamp(text)) else { panic!("{text} must fail") };
            assert!(why.contains("can't use"), "{why}");
        }
    }
}

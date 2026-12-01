//! Marks drawn onto a copy: text, highlights, pen strokes and signatures.
//!
//! Marks become ordinary page content, not annotations, so every reader shows them and nothing can hide them.

use std::sync::Arc;

use pdfium_render::prelude::*;

use crate::CoreError;
use crate::pdf::{PdfFile, PdfTextBox, bad};

/// A point on a page as drawn, in points from its top-left corner (like [`PdfTextBox`]).
#[derive(Clone, Copy, uniffi::Record)]
pub struct PdfPoint {
    pub x: f32,
    pub y: f32,
}

/// One mark to draw on a page. Colors are ARGB; sizes are in points.
#[derive(uniffi::Enum)]
pub enum PdfMark {
    /// Pen strokes (a signature is pen strokes too), drawn with round ends and corners.
    Ink { page: u32, strokes: Vec<Vec<PdfPoint>>, color: u32, width: f32 },
    /// One line of Helvetica whose baseline starts at `x`, `y`.
    Text { page: u32, x: f32, y: f32, text: String, size: f32, color: u32 },
    /// A filled box; a translucent color lets the page show through.
    Highlight { page: u32, area: PdfTextBox, color: u32 },
}

impl PdfMark {
    fn page(&self) -> u32 {
        match self {
            PdfMark::Ink { page, .. } | PdfMark::Text { page, .. } | PdfMark::Highlight { page, .. } => *page,
        }
    }
}

/// A copy of `file` with `marks` drawn on its pages, later marks over earlier ones, as the bytes of a new PDF.
#[uniffi::export]
pub fn pdf_add_marks(file: Arc<PdfFile>, mut marks: Vec<PdfMark>) -> Result<Vec<u8>, CoreError> {
    for mark in &marks {
        if let PdfMark::Text { text, .. } = mark {
            check_text(text)?;
        }
    }
    // Stable: marks on one page keep their order.
    marks.sort_by_key(PdfMark::page);
    file.edit_copy(move |doc| {
        let font = doc.fonts_mut().helvetica();
        for on_page in marks.chunk_by(|a, b| a.page() == b.page()) {
            let mut page = doc.pages().get(on_page[0].page() as PdfPageIndex).map_err(bad)?;
            page.set_content_regeneration_strategy(PdfPageContentRegenerationStrategy::Manual);
            let to_page = PageSpace::of(&page)?;
            for mark in on_page {
                draw(doc, &mut page, &to_page, font, mark).map_err(bad)?;
            }
            page.regenerate_content().map_err(bad)?;
        }
        Ok(())
    })
}

/// The built-in fonts only carry Latin-1 letters; anything else would come out as nothing or as boxes.
fn check_text(text: &str) -> Result<(), CoreError> {
    match text.chars().find(|&c| !matches!(c as u32, 0x20..=0x7E | 0xA0..=0xFF)) {
        None => Ok(()),
        Some(c) if c.is_control() => Err(CoreError::BadFile("Added text must be a single line.".into())),
        Some(c) => Err(CoreError::BadFile(format!(
            "Added text can't include \"{c}\": only Latin letters, digits and common symbols work for now."
        ))),
    }
}

fn color(argb: u32) -> PdfColor {
    let [a, r, g, b] = argb.to_be_bytes();
    PdfColor::new(r, g, b, a)
}

fn draw<'a>(
    doc: &PdfDocument<'a>,
    page: &mut PdfPage<'a>,
    to_page: &PageSpace,
    font: PdfFontToken,
    mark: &PdfMark,
) -> Result<(), PdfiumError> {
    let pt = |p: PdfPoint| {
        let (x, y) = to_page.point(p.x, p.y);
        (PdfPoints::new(x), PdfPoints::new(y))
    };
    match mark {
        PdfMark::Ink { strokes, color: c, width, .. } => {
            for stroke in strokes.iter().filter(|s| !s.is_empty()) {
                let (x, y) = pt(stroke[0]);
                let mut path = PdfPagePathObject::new(doc, x, y, Some(color(*c)), Some(PdfPoints::new(*width)), None)?;
                path.set_line_cap(PdfPageObjectLineCap::Round)?;
                path.set_line_join(PdfPageObjectLineJoin::Round)?;
                // A tap is a dot: a zero-length line with round ends.
                for &p in if stroke.len() == 1 { &stroke[..] } else { &stroke[1..] } {
                    let (x, y) = pt(p);
                    path.line_to(x, y)?;
                }
                page.objects_mut().add_path_object(path)?;
            }
        }
        PdfMark::Highlight { area: a, color: c, .. } => {
            let corners = [(a.left, a.top), (a.right, a.top), (a.right, a.bottom), (a.left, a.bottom)].map(|(x, y)| pt(PdfPoint { x, y }));
            let mut path = PdfPagePathObject::new(doc, corners[0].0, corners[0].1, None, None, Some(color(*c)))?;
            for (x, y) in &corners[1..] {
                path.line_to(*x, *y)?;
            }
            path.close_path()?;
            page.objects_mut().add_path_object(path)?;
        }
        PdfMark::Text { x, y, text, size, color: c, .. } => {
            let mut obj = PdfPageTextObject::new(doc, text, font, PdfPoints::new(*size))?;
            obj.set_fill_color(color(*c))?;
            // Upright as drawn: the text's x axis runs along the drawn page's, its y axis up the drawn page.
            let (ex, ey) = to_page.point(*x, *y);
            let (ax, ay) = to_page.x_unit;
            let (bx, by) = to_page.y_unit;
            obj.transform(ax, ay, -bx, -by, ex, ey)?;
            page.objects_mut().add_text_object(obj)?;
        }
    }
    Ok(())
}

/// Maps points on the page as drawn (top-left origin, rotation applied) to PDF user space, which the page's
/// /Rotate and crop box origin make differ. An affine map, found from where three corners land.
struct PageSpace {
    origin: (f32, f32),
    /// User-space step for one drawn point to the right.
    x_unit: (f32, f32),
    /// User-space step for one drawn point down.
    y_unit: (f32, f32),
}

impl PageSpace {
    fn of(page: &PdfPage) -> Result<Self, CoreError> {
        // PDFium maps device pixels to page space (rotation and crop box included); 64 pixels per point keeps sub-point precision.
        const PER_POINT: f32 = 64.0;
        let (w, h) = ((page.width().value * PER_POINT).round() as Pixels, (page.height().value * PER_POINT).round() as Pixels);
        let device = PdfRenderConfig::new().set_fixed_size(w, h);
        let at = |x, y| page.pixels_to_points(x, y, &device).map(|(x, y)| (x.value, y.value)).map_err(bad);
        let (o, r, d) = (at(0, 0)?, at(w, 0)?, at(0, h)?);
        let step = |to: (f32, f32), pixels: Pixels| {
            let per = PER_POINT / pixels.max(1) as f32;
            ((to.0 - o.0) * per, (to.1 - o.1) * per)
        };
        Ok(Self { origin: o, x_unit: step(r, w), y_unit: step(d, h) })
    }

    fn point(&self, x: f32, y: f32) -> (f32, f32) {
        (
            self.origin.0 + self.x_unit.0 * x + self.y_unit.0 * y,
            self.origin.1 + self.x_unit.1 * x + self.y_unit.1 * y,
        )
    }
}

#[cfg(test)]
mod tests {
    use super::{PdfMark, PdfPoint, pdf_add_marks};
    use crate::CoreError;
    use crate::pdf::{PdfFile, PdfTextBox, bad};
    use pdfium_render::prelude::*;
    use std::sync::Arc;

    fn fixture(name: &str) -> Vec<u8> {
        std::fs::read(format!("{}/tests/fixtures/pdf/{name}", env!("CARGO_MANIFEST_DIR"))).unwrap()
    }

    /// Page `index` drawn one pixel per point.
    fn render(pdf: &PdfFile, index: u32) -> (u32, Vec<u8>) {
        let width = pdf.page_size(index).unwrap().width.round() as u32;
        let img = pdf.render(index, width).unwrap().unwrap();
        assert_eq!(img.width, width);
        (width, img.pixels)
    }

    /// The smallest box (left, top, right, bottom in pixels) around every pixel that differs between two renders.
    fn changed(before: &(u32, Vec<u8>), after: &(u32, Vec<u8>)) -> Option<(u32, u32, u32, u32)> {
        let w = before.0;
        let mut bounds: Option<(u32, u32, u32, u32)> = None;
        for (i, (a, b)) in before.1.as_chunks::<4>().0.iter().zip(after.1.as_chunks::<4>().0).enumerate() {
            if a.iter().zip(b).any(|(a, b)| a.abs_diff(*b) > 8) {
                let (x, y) = (i as u32 % w, i as u32 / w);
                bounds = Some(match bounds {
                    None => (x, y, x, y),
                    Some((l, t, r, b)) => (l.min(x), t.min(y), r.max(x), b.max(y)),
                });
            }
        }
        bounds
    }

    fn pixel(img: &(u32, Vec<u8>), x: u32, y: u32) -> [u8; 4] {
        let i = (y * img.0 + x) as usize * 4;
        img.1[i..i + 4].try_into().unwrap()
    }

    fn near(got: (u32, u32, u32, u32), want: (f32, f32, f32, f32), slack: f32) {
        let ok = [(got.0, want.0), (got.1, want.1), (got.2, want.2), (got.3, want.3)].iter().all(|&(g, w)| (g as f32 - w).abs() <= slack);
        assert!(ok, "changed {got:?}, expected about {want:?}");
    }

    fn marked(pdf: &Arc<PdfFile>, marks: Vec<PdfMark>) -> Arc<PdfFile> {
        PdfFile::open(pdf_add_marks(pdf.clone(), marks).unwrap(), None).unwrap()
    }

    fn ink(page: u32, points: &[(f32, f32)], width: f32) -> PdfMark {
        let stroke = points.iter().map(|&(x, y)| PdfPoint { x, y }).collect();
        PdfMark::Ink { page, strokes: vec![stroke], color: 0xFFFF0000, width }
    }

    #[test]
    fn ink_draws_where_asked_and_nowhere_else() {
        let pdf = PdfFile::open(fixture("tracemonkey.pdf"), None).unwrap();
        let out = marked(&pdf, vec![ink(1, &[(100.0, 200.0), (300.0, 200.0), (300.0, 260.0)], 6.0)]);
        assert_eq!(changed(&render(&pdf, 0), &render(&out, 0)), None, "other pages are untouched");
        let after = render(&out, 1);
        near(changed(&render(&pdf, 1), &after).unwrap(), (97.0, 197.0, 303.0, 263.0), 2.0);
        assert_eq!(&pixel(&after, 200, 200)[..3], &[255, 0, 0]);
        assert_eq!(pdf.page_count(), out.page_count());
    }

    #[test]
    fn highlight_is_translucent() {
        let pdf = PdfFile::open(fixture("tracemonkey.pdf"), None).unwrap();
        let area = PdfTextBox { left: 50.0, top: 400.0, right: 250.0, bottom: 440.0 };
        let out = marked(&pdf, vec![PdfMark::Highlight { page: 0, area, color: 0x66FFEB3B }]);
        let (before, after) = (render(&pdf, 0), render(&out, 0));
        near(changed(&before, &after).unwrap(), (50.0, 400.0, 249.0, 439.0), 1.0);
        // Somewhere inside, the page's dark text still shows through.
        let dark = |img: &(u32, Vec<u8>), below| (51..249).flat_map(|x| (401..439).map(move |y| (x, y))).filter(|&(x, y)| pixel(img, x, y)[0] < below).count();
        assert!(dark(&before, 60) > 0 && dark(&after, 160) > 0, "{} {}", dark(&before, 60), dark(&after, 160));
        let [r, g, b, _] = pixel(&after, 52, 438);
        assert!(r > 240 && g > 240 && b < 230 && b > 120, "translucent yellow over white: {:?}", (r, g, b));
    }

    #[test]
    fn text_is_written_at_its_baseline_and_readable() {
        let pdf = PdfFile::open(fixture("tracemonkey.pdf"), None).unwrap();
        let text = PdfMark::Text { page: 0, x: 60.0, y: 560.0, text: "MARKED café".into(), size: 20.0, color: 0xFF0000FF };
        let out = marked(&pdf, vec![text]);
        assert!(out.page_text(0).unwrap().unwrap().contains("MARKED café"));
        let (l, t, r, b) = changed(&render(&pdf, 0), &render(&out, 0)).unwrap();
        assert!((l as f32 - 60.0).abs() <= 3.0 && (b as f32 - 560.0).abs() <= 6.0 && t > 535 && r > 150, "{:?}", (l, t, r, b));
    }

    #[test]
    fn marks_land_as_drawn_on_rotated_and_cropped_pages() {
        let pdf = PdfFile::open(fixture("tracemonkey.pdf"), None).unwrap();
        let mut sizes = Vec::new();
        for rotation in [PdfPageRenderRotation::Degrees90, PdfPageRenderRotation::Degrees180, PdfPageRenderRotation::Degrees270] {
            let bytes = pdf
                .edit_copy(move |doc| {
                    let mut page = doc.pages().get(0).map_err(bad)?;
                    page.boundaries_mut().set_crop(PdfRect::new_from_values(100.0, 50.0, 700.0, 500.0)).map_err(bad)?;
                    page.set_rotation(rotation);
                    Ok(())
                })
                .unwrap();
            let turned = PdfFile::open(bytes, None).unwrap();
            let size = turned.page_size(0).unwrap();
            sizes.push((size.width, size.height));
            let out = marked(&turned, vec![
                ink(0, &[(40.0, 30.0), (200.0, 30.0)], 4.0),
                PdfMark::Text { page: 0, x: 40.0, y: 150.0, text: "WWWWWWWW".into(), size: 30.0, color: 0xFF000000 },
            ]);
            let (before, after) = (render(&turned, 0), render(&out, 0));
            // The stroke alone, above the text.
            let only_ink = (before.0, before.1[..(before.0 * 100 * 4) as usize].to_vec());
            let ink_after = (after.0, after.1[..(after.0 * 100 * 4) as usize].to_vec());
            near(changed(&only_ink, &ink_after).unwrap(), (38.0, 28.0, 202.0, 32.0), 2.0);
            // Upright text reads left to right from its start, sitting on its baseline.
            let rest = |img: &(u32, Vec<u8>)| (img.0, img.1[(img.0 * 100 * 4) as usize..].to_vec());
            let (l, t, r, b) = changed(&rest(&before), &rest(&after)).unwrap();
            let (t, b) = (t + 100, b + 100);
            assert!((l as f32 - 40.0).abs() <= 3.0 && (b as f32 - 150.0).abs() <= 3.0 && b - t < 30 && r > 250, "{rotation:?}: {:?}", (l, t, r, b));
        }
        assert_eq!(sizes, [(600.0, 450.0), (450.0, 600.0), (600.0, 450.0)]);
    }

    #[test]
    fn locked_files_stay_locked() {
        let pdf = PdfFile::open(fixture("issue6010_1.pdf"), Some("abc".into())).unwrap();
        let bytes = pdf_add_marks(pdf, vec![ink(0, &[(10.0, 10.0)], 5.0)]).unwrap();
        assert!(matches!(PdfFile::open(bytes.clone(), None), Err(CoreError::PasswordRequired)));
        assert!(PdfFile::open(bytes, Some("abc".into())).is_ok());
    }

    #[test]
    fn text_outside_latin_1_is_refused() {
        let pdf = PdfFile::open(fixture("tracemonkey.pdf"), None).unwrap();
        let text = |t: &str| PdfMark::Text { page: 0, x: 10.0, y: 10.0, text: t.into(), size: 12.0, color: 0xFF000000 };
        for bad in ["Привет", "naïve ✓", "two\nlines"] {
            assert!(matches!(pdf_add_marks(pdf.clone(), vec![text(bad)]), Err(CoreError::BadFile(_))), "{bad}");
        }
        assert!(pdf_add_marks(pdf, vec![text("Ünïcödé-free ±½")]).is_ok());
    }
}

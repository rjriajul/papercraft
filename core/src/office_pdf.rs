//! Word, Excel and PowerPoint files as new PDFs. Each page is a picture of the page with its text laid invisibly over
//! the words, like a scanned page that has been read, so the PDF can be searched and copied from.

use std::sync::Arc;
use std::sync::atomic::Ordering;

use pdfium_render::prelude::*;

use crate::CoreError;
use crate::office::{OfficeDoc, PrintPage, PrintText};
use crate::pdf::{NEXT_ID, ask, engine_stopped};

/// Pictures are drawn at this many dots per inch, so text stays sharp printed and zoomed in.
const DPI: f32 = 200.0;
/// Points (1/72 inch) per pixel at 96 dpi.
const PT: f32 = 0.75;

fn failed(_: PdfiumError) -> CoreError {
    CoreError::BadFile("Papercraft couldn't make the PDF.".into())
}

/// A PDF being made from an office file, one page per call so the caller can show progress and stop between pages.
/// Only one page is held in memory at a time; the PDF so far waits on the PDF engine's thread.
#[derive(uniffi::Object)]
pub struct OfficePdf {
    doc: Arc<OfficeDoc>,
    /// Key of the PDF in the engine thread's table.
    id: u64,
    pages: u32,
}

#[uniffi::export]
impl OfficePdf {
    #[uniffi::constructor]
    pub fn new(doc: Arc<OfficeDoc>) -> Result<Arc<Self>, CoreError> {
        let pages = doc.print_count()?;
        if pages == 0 {
            return Err(CoreError::BadFile("This file has nothing to put in a PDF.".into()));
        }
        let id = NEXT_ID.fetch_add(1, Ordering::Relaxed);
        ask(move |engine| {
            let pdf = engine.pdfium.create_new_pdf().map_err(failed)?;
            engine.docs.insert(id, pdf);
            Ok(())
        })?;
        Ok(Arc::new(Self { doc, id, pages }))
    }

    /// Pages the PDF gets: the file's pages or slides, and as many as each sheet needs to print.
    pub fn page_count(&self) -> u32 {
        self.pages
    }

    /// Draws page `index` and adds it after the pages added so far; call it for each page in order.
    pub fn add_page(&self, index: u32) -> Result<(), CoreError> {
        let page = self.doc.print_page(index, DPI / 96.0)?.ok_or_else(engine_stopped)?;
        let picture = Picture::of(&page.png)?;
        let id = self.id;
        ask(move |engine| {
            let doc = engine.docs.get_mut(&id).ok_or_else(engine_stopped)?;
            add_page(doc, page, picture).map_err(failed)
        })
    }

    /// The PDF with the pages added so far.
    pub fn finish(&self) -> Result<Vec<u8>, CoreError> {
        let id = self.id;
        ask(move |engine| engine.docs.get(&id).ok_or_else(engine_stopped)?.save_to_bytes().map_err(failed))
    }
}

impl Drop for OfficePdf {
    fn drop(&mut self) {
        let id = self.id;
        let _ = ask(move |engine| {
            engine.docs.remove(&id);
            Ok(())
        });
    }
}

/// A page picture as PDFium takes it: blue, green, red bytes, or one grey byte for a page with no colour; rows padded
/// to 4 bytes. PDFium stores it losslessly (Flate): on Word and Excel pages that is half the size of a good JPEG, and
/// grey a third smaller again.
struct Picture {
    width: u32,
    height: u32,
    format: PdfBitmapFormat,
    bytes: Vec<u8>,
}

impl Picture {
    /// Decodes `png`, laying any transparency on white paper.
    fn of(png: &[u8]) -> Result<Self, CoreError> {
        let rgba = image::load_from_memory_with_format(png, image::ImageFormat::Png)
            .map_err(|_| CoreError::BadFile("A page couldn't be drawn.".into()))?
            .into_rgba8();
        let (width, height) = rgba.dimensions();
        let grey = rgba.pixels().all(|p| p[0] == p[1] && p[1] == p[2]);
        let (format, size) = if grey { (PdfBitmapFormat::Gray, 1) } else { (PdfBitmapFormat::BGR, 3) };
        let stride = (width as usize * size).div_ceil(4) * 4;
        let mut bytes = vec![0; stride * height as usize];
        for (row, pixels) in bytes.chunks_exact_mut(stride).zip(rgba.rows()) {
            for (out, pixel) in row.chunks_exact_mut(size).zip(pixels) {
                let [r, g, b, a] = pixel.0.map(u32::from);
                let on_white = |c: u32| ((c * a + 255 * (255 - a)) / 255) as u8;
                out.copy_from_slice(&[on_white(b), on_white(g), on_white(r)][..size]);
            }
        }
        Ok(Self { width, height, format, bytes })
    }
}

fn add_page(doc: &mut PdfDocument, page: PrintPage, mut picture: Picture) -> Result<(), PdfiumError> {
    let height = page.height * PT;
    let mut image = PdfPageImageObject::new(doc)?;
    let bitmap = PdfBitmap::from_bytes(picture.width as Pixels, picture.height as Pixels, picture.format, &mut picture.bytes)?;
    image.set_bitmap(&bitmap)?;
    drop(bitmap);
    let [left, top, w, h] = page.image.map(|v| v * PT);
    image.scale(w, h)?;
    image.translate(PdfPoints::new(left), PdfPoints::new(height - top - h))?;

    let font = doc.fonts_mut().helvetica();
    let mut words = Vec::new();
    for word in &joined(page.words.into_iter().filter(|word| encodable(&word.text))) {
        let size = word.size * PT;
        if !(size.is_finite() && size > 0.0) {
            continue;
        }
        let mut text = PdfPageTextObject::new(doc, &word.text, font, PdfPoints::new(size))?;
        text.set_render_mode(PdfPageTextRenderMode::Invisible)?;
        // Stretched or squeezed to the width the words are drawn, so selecting them highlights the drawn words.
        let natural = text.width()?.value;
        let width = word.width.map_or(natural, |w| w * PT);
        if natural > 0.0 && width > 0.0 {
            text.scale(width / natural, 1.0)?;
        }
        text.translate(PdfPoints::new(word.x * PT - word.align * width), PdfPoints::new(height - word.baseline * PT))?;
        words.push(text);
    }

    let size = PdfPagePaperSize::new_custom(PdfPoints::new(page.width * PT), PdfPoints::new(height));
    let mut pdf_page = doc.pages_mut().create_page_at_end(size)?;
    pdf_page.set_content_regeneration_strategy(PdfPageContentRegenerationStrategy::Manual);
    pdf_page.objects_mut().add_image_object(image)?;
    for text in words {
        pdf_page.objects_mut().add_text_object(text)?;
    }
    pdf_page.regenerate_content()
}

/// `words` with each run that starts where the one before it ends, on its line and in its size, joined to that one.
/// Engines may place text a letter at a time; as one run, a line reads back with the spaces between its words.
fn joined(words: impl IntoIterator<Item = PrintText>) -> Vec<PrintText> {
    let mut out: Vec<PrintText> = Vec::new();
    for word in words {
        if let Some(last) = out.last_mut()
            && let (Some(last_width), Some(width)) = (last.width, word.width)
            && (word.baseline - last.baseline).abs() < 0.5
            && (word.size - last.size).abs() < 0.1
            && (word.x - (last.x + last_width)).abs() < word.size * 0.2
        {
            last.text.push_str(&word.text);
            last.width = Some(word.x + width - last.x);
            continue;
        }
        out.push(word);
    }
    out
}

/// Whether the built-in font's encoding (Windows Latin 1) holds every character of `text`.
// Limit: other scripts (Cyrillic, Greek, CJK, Arabic) are left out of the text layer; a font of our own with a ToUnicode
// map (PdfFonts::load_cid_type2_from_bytes) would carry them.
fn encodable(text: &str) -> bool {
    !encoding_rs::WINDOWS_1252.encode(text).2
}

#[cfg(test)]
mod tests {
    use std::sync::Arc;

    use super::{OfficePdf, joined};
    use crate::office::{OfficeDoc, OfficeFamily, PrintText};
    use crate::pdf::PdfFile;

    #[test]
    fn letters_placed_one_by_one_join_into_their_line() {
        let run = |text: &str, x: f32, baseline: f32| PrintText { text: text.into(), x, baseline, width: Some(10.0), align: 0.0, size: 12.0 };
        let joined = joined([run("a", 0.0, 20.0), run(" ", 10.0, 20.0), run("b", 20.0, 20.0), run("c", 100.0, 20.0), run("d", 110.0, 40.0)]);
        let texts: Vec<_> = joined.iter().map(|w| (w.text.as_str(), w.x, w.width)).collect();
        assert_eq!(texts, [("a b", 0.0, Some(30.0)), ("c", 100.0, Some(10.0)), ("d", 110.0, Some(10.0))]);
    }

    fn convert(name: &str, family: OfficeFamily) -> Arc<PdfFile> {
        let bytes = std::fs::read(format!("{}/tests/fixtures/{name}", env!("CARGO_MANIFEST_DIR"))).unwrap();
        let pdf = OfficePdf::new(OfficeDoc::open(bytes, family).unwrap()).unwrap();
        for page in 0..pdf.page_count() {
            pdf.add_page(page).unwrap();
        }
        let bytes = pdf.finish().unwrap();
        eprintln!("{name}: {} pages, {} KB", pdf.page_count(), bytes.len() / 1024);
        PdfFile::open(bytes, None).unwrap()
    }

    fn size(pdf: &PdfFile, page: u32) -> (f32, f32) {
        let size = pdf.page_size(page).unwrap();
        (size.width.round(), size.height.round())
    }

    /// Pixels that are not white paper on the page drawn 400 px wide: the picture is there.
    fn ink(pdf: &PdfFile, page: u32) -> usize {
        let img = pdf.render(page, 400).unwrap().unwrap();
        img.pixels.chunks_exact(4).filter(|p| p[..3].iter().any(|&c| c < 200)).count()
    }

    // Bug51170.docx: Apache POI test-data (Apache-2.0), seven A4 pages.
    #[test]
    fn word_pages_keep_their_size_and_text() {
        let pdf = convert("docx/Bug51170.docx", OfficeFamily::Document);
        assert_eq!(pdf.page_count(), 7);
        assert_eq!(size(&pdf, 0), (595.0, 842.0));
        assert!(ink(&pdf, 0) > 2000, "a grey page draws");
        let text = pdf.page_text(0).unwrap().unwrap();
        assert!(text.contains("ASSOCIAÇÃO DENOMINADA") && text.contains("INDUSTRIA DO GOLFE"), "{text}");
    }

    // KEY02.pptx: Apache POI test-data (Apache-2.0), one 13.33 x 7.5 inch slide.
    #[test]
    fn slides_keep_their_size_and_text() {
        let pdf = convert("pptx/KEY02.pptx", OfficeFamily::Presentation);
        assert_eq!(pdf.page_count(), 1);
        assert_eq!(size(&pdf, 0), (960.0, 540.0));
        assert!(ink(&pdf, 0) > 2000, "a colour page draws");
        let text = pdf.page_text(0).unwrap().unwrap();
        assert!(text.contains("Dean Hachamovitch"), "{text}");
    }

    // simple-monthly-budget.xlsx: Apache POI test-data (Apache-2.0).
    #[test]
    fn sheets_print_on_a4_with_their_text() {
        let pdf = convert("sheets/simple-monthly-budget.xlsx", OfficeFamily::Spreadsheet);
        assert!(pdf.page_count() >= 1);
        let (w, h) = size(&pdf, 0);
        assert!(matches!((w, h), (595.0, 842.0) | (842.0, 595.0)), "{w} x {h}");
        let text = (0..pdf.page_count()).map(|p| pdf.page_text(p).unwrap().unwrap()).collect::<String>();
        assert!(text.contains("MONTHLY INCOME"), "{text}");
    }

    #[test]
    fn other_scripts_are_left_out_of_the_text_layer_without_failing() {
        // WordWithAttachments.docx: Apache POI test-data (Apache-2.0). Its Russian runs can't be written in the built-in
        // font, so they stay picture only; the English beside them is still text.
        let pdf = convert("docx/WordWithAttachments.docx", OfficeFamily::Document);
        let text = pdf.page_text(0).unwrap().unwrap();
        assert!(text.contains("dictionary") && !text.contains("Словарь"), "{text}");
    }
}

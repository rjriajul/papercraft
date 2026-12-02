//! Compress PDF: big photos redrawn smaller as JPEG, every stream compressed, unused objects dropped.

use std::collections::HashMap;
use std::sync::Arc;

use image::codecs::jpeg::JpegEncoder;
use image::imageops::FilterType;
use image::{ColorType, DynamicImage, GrayImage, ImageFormat, RgbImage};
use lopdf::content::Content;
use lopdf::{DEFAULT_MAX_DECOMPRESSED_SIZE, Dictionary, Document, Object, ObjectId, Stream};

use crate::CoreError;
use crate::pdf::PdfFile;
use crate::pdf_secure::{cant_rewrite, lock, plain_bytes, save};

#[derive(uniffi::Enum)]
pub enum CompressLevel {
    /// Photos at about 150 dpi, JPEG quality 75: still sharp on screen and on paper.
    Recommended,
    /// Photos at about 100 dpi, JPEG quality 60: smaller, a little softer.
    Strong,
}

// Limit: an image over 40 MP stays as it is, so its decoded pixels (up to 120 MB) never fill memory.
const MAX_PIXELS: u64 = 40_000_000;
/// How deep forms drawn inside forms are followed.
const MAX_DEPTH: u32 = 12;
/// An image is redrawn only when it shrinks below this share of its width; less isn't worth a JPEG pass.
const WORTH_IT: f32 = 0.8;

type Matrix = [f32; 6];
const IDENTITY: Matrix = [1.0, 0.0, 0.0, 1.0, 0.0, 0.0];

/// A smaller copy of `file`, as the bytes of a new PDF. Text, links, bookmarks, forms and the password stay.
/// The copy may come out no smaller than the file; the caller compares.
#[uniffi::export]
pub fn pdf_compress(file: Arc<PdfFile>, level: CompressLevel) -> Result<Vec<u8>, CoreError> {
    let (dpi, quality) = match level {
        CompressLevel::Recommended => (150.0, 75),
        CompressLevel::Strong => (100.0, 60),
    };
    let mut doc = Document::load_mem(&plain_bytes(&file)?).map_err(cant_rewrite)?;
    for (id, drawn) in drawn_sizes(&doc) {
        let Ok(Object::Stream(image)) = doc.get_object(id) else { continue };
        let Some((jpeg, width, height)) = smaller(&doc, image, drawn, dpi, quality) else { continue };
        let Ok(Object::Stream(image)) = doc.get_object_mut(id) else { continue };
        image.dict.set("Filter", "DCTDecode");
        image.dict.remove(b"DecodeParms");
        image.dict.set("Width", i64::from(width));
        image.dict.set("Height", i64::from(height));
        image.set_content(jpeg);
    }
    doc.prune_objects();
    doc.compress();
    if let Some(password) = &file.password {
        lock(&mut doc, password)?;
    }
    save(&mut doc)
}

/// The largest size, in points, each image XObject is drawn at on the pages. Empty when some page's drawing
/// can't be followed, so no image changes on a guess.
// Limit: images drawn only by annotations, patterns or inline in the content aren't found, so they stay as they are.
fn drawn_sizes(doc: &Document) -> HashMap<ObjectId, (f32, f32)> {
    let mut sizes = HashMap::new();
    for page in doc.page_iter() {
        let Ok((own, inherited)) = doc.get_page_resources(page) else { return HashMap::new() };
        let resources: Vec<&Dictionary> = own.into_iter().chain(inherited.iter().filter_map(|&id| doc.get_dictionary(id).ok())).collect();
        let content = doc.get_page_content_with_limit(page, DEFAULT_MAX_DECOMPRESSED_SIZE).ok();
        if walk(doc, content, &xobjects_in(doc, &resources), IDENTITY, 0, &mut sizes).is_none() {
            return HashMap::new();
        }
    }
    sizes
}

/// The /XObject dictionaries of `resources`, nearest first.
fn xobjects_in<'a>(doc: &'a Document, resources: &[&'a Dictionary]) -> Vec<&'a Dictionary> {
    resources.iter().filter_map(|r| r.get_deref(b"XObject", doc).ok()?.as_dict().ok()).collect()
}

/// Follows `content`, drawn at `ctm`, noting the size of every image it draws. `None` when it can't be followed.
fn walk(
    doc: &Document,
    content: Option<Vec<u8>>,
    xobjects: &[&Dictionary],
    ctm: Matrix,
    depth: u32,
    sizes: &mut HashMap<ObjectId, (f32, f32)>,
) -> Option<()> {
    let ops = Content::decode(&content?).ok()?;
    let mut saved = Vec::new();
    let mut m = ctm;
    for op in ops.operations {
        match op.operator.as_str() {
            "q" => saved.push(m),
            "Q" => m = saved.pop().unwrap_or(ctm),
            "cm" => m = mul(&matrix(&op.operands)?, &m),
            "Do" => {
                let name = op.operands.first().and_then(|n| n.as_name().ok());
                let Some(id) = name.and_then(|n| xobjects.iter().find_map(|d| d.get(n).ok()?.as_reference().ok())) else { continue };
                let Ok(Object::Stream(x)) = doc.get_object(id) else { continue };
                match x.dict.get(b"Subtype").and_then(Object::as_name) {
                    // The image fills the unit square, so its drawn sides are the matrix's first two rows.
                    Ok(b"Image") => {
                        let size = sizes.entry(id).or_insert((0.0, 0.0));
                        size.0 = size.0.max(m[0].hypot(m[1]));
                        size.1 = size.1.max(m[2].hypot(m[3]));
                    }
                    Ok(b"Form") => {
                        if depth >= MAX_DEPTH {
                            return None;
                        }
                        // A form without its own resources uses its page's.
                        let own = x.dict.get_deref(b"Resources", doc).and_then(Object::as_dict).ok().map(|r| xobjects_in(doc, &[r]));
                        let at = x.dict.get(b"Matrix").and_then(Object::as_array).ok().and_then(|a| matrix(a)).unwrap_or(IDENTITY);
                        walk(doc, x.decompressed_content().ok(), own.as_deref().unwrap_or(xobjects), mul(&at, &m), depth + 1, sizes)?;
                    }
                    _ => {}
                }
            }
            _ => {}
        }
    }
    Some(())
}

fn matrix(operands: &[Object]) -> Option<Matrix> {
    let v: Vec<f32> = operands.iter().map(|o| o.as_float().ok()).collect::<Option<_>>()?;
    v.try_into().ok()
}

/// `a` then `b`, in PDF's row-vector convention.
fn mul(a: &Matrix, b: &Matrix) -> Matrix {
    [
        a[0] * b[0] + a[1] * b[2],
        a[0] * b[1] + a[1] * b[3],
        a[2] * b[0] + a[3] * b[2],
        a[2] * b[1] + a[3] * b[3],
        a[4] * b[0] + a[5] * b[2] + b[4],
        a[4] * b[1] + a[5] * b[3] + b[5],
    ]
}

/// The JPEG to put in place of `image`, which is drawn at most `drawn` points, and its pixel size. `None` when
/// the image is no sharper than `dpi`, the JPEG wouldn't be smaller, or the image can't safely become a JPEG.
fn smaller(doc: &Document, image: &Stream, drawn: (f32, f32), dpi: f32, quality: u8) -> Option<(Vec<u8>, u32, u32)> {
    let d = &image.dict;
    // Masks, transparency and decode arrays don't survive as a plain JPEG.
    if [&b"ImageMask"[..], b"Mask", b"SMask", b"SMaskInData", b"Decode"].iter().any(|k| d.has(k)) {
        return None;
    }
    if d.get(b"BitsPerComponent").and_then(Object::as_i64).ok()? != 8 {
        return None;
    }
    let width = u32::try_from(d.get(b"Width").and_then(Object::as_i64).ok()?).ok().filter(|&w| w > 0)?;
    let height = u32::try_from(d.get(b"Height").and_then(Object::as_i64).ok()?).ok().filter(|&h| h > 0)?;
    let channels = channels(doc, d.get_deref(b"ColorSpace", doc).ok()?)?;
    let scale = (drawn.0 / 72.0 * dpi / width as f32).max(drawn.1 / 72.0 * dpi / height as f32);
    if scale.is_nan() || scale >= WORTH_IT || u64::from(width) * u64::from(height) > MAX_PIXELS {
        return None;
    }
    let pixels = match image.filters().unwrap_or_default().as_slice() {
        // A JPEG with its own decode settings (such as no colour transform) might come back in the wrong colours.
        [b"DCTDecode"] if !d.has(b"DecodeParms") => image::load_from_memory_with_format(&image.content, ImageFormat::Jpeg).ok()?,
        [] | [b"FlateDecode"] => {
            let raw = image.decompressed_content().ok()?;
            if raw.len() as u64 != u64::from(width) * u64::from(height) * u64::from(channels) {
                return None;
            }
            match channels {
                1 => DynamicImage::ImageLuma8(GrayImage::from_raw(width, height, raw)?),
                _ => DynamicImage::ImageRgb8(RgbImage::from_raw(width, height, raw)?),
            }
        }
        // JBIG2, JPEG 2000, CCITT and the rest stay as they are.
        _ => return None,
    };
    let fits = (pixels.width(), pixels.height()) == (width, height)
        && matches!((channels, pixels.color()), (1, ColorType::L8) | (3, ColorType::Rgb8));
    if !fits {
        return None;
    }
    let (w, h) = (((width as f32 * scale).round() as u32).max(1), ((height as f32 * scale).round() as u32).max(1));
    let small = pixels.resize_exact(w, h, FilterType::Triangle);
    let mut jpeg = Vec::new();
    JpegEncoder::new_with_quality(&mut jpeg, quality).encode_image(&small).ok()?;
    (jpeg.len() < image.content.len()).then_some((jpeg, w, h))
}

/// Colour components of a gray or RGB colour space; `None` for any other (CMYK, indexed, Lab, separations).
fn channels(doc: &Document, space: &Object) -> Option<u8> {
    match space {
        Object::Name(n) if n == b"DeviceGray" => Some(1),
        Object::Name(n) if n == b"DeviceRGB" => Some(3),
        Object::Array(a) if a.len() == 2 && a[0].as_name().ok()? == b"ICCBased" => {
            let profile = doc.dereference(&a[1]).ok()?.1.as_stream().ok()?;
            match profile.dict.get(b"N").and_then(Object::as_i64).ok()? {
                1 => Some(1),
                3 => Some(3),
                _ => None,
            }
        }
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::pdf_create::{JpegPage, PhotoPageSize, pdf_from_jpegs};
    use crate::pdf_secure::tests::{bookmarks_and_fields, fixture, with_bookmark_and_field};

    /// One 2400 x 1600 photo on an A4 page: photo.jpg (red left half, blue right half) scaled up, saved at quality 95.
    fn big_photo_pdf() -> Vec<u8> {
        let photo = image::load_from_memory(&fixture("photo.jpg")).unwrap();
        let mut jpeg = Vec::new();
        JpegEncoder::new_with_quality(&mut jpeg, 95).encode_image(&photo.resize_exact(2400, 1600, FilterType::Triangle)).unwrap();
        pdf_from_jpegs(vec![JpegPage { jpeg, width: 2400, height: 1600 }], PhotoPageSize::A4).unwrap()
    }

    fn texts(pdf: &PdfFile) -> Vec<String> {
        (0..pdf.page_count()).map(|i| pdf.page_text(i).unwrap().unwrap()).collect()
    }

    #[test]
    fn big_photos_get_smaller() {
        let before = big_photo_pdf();
        let pdf = PdfFile::open(before.clone(), None).unwrap();
        let recommended = pdf_compress(pdf.clone(), CompressLevel::Recommended).unwrap();
        let strong = pdf_compress(pdf.clone(), CompressLevel::Strong).unwrap();
        assert!(recommended.len() < before.len() / 2, "{} -> {}", before.len(), recommended.len());
        assert!(strong.len() < recommended.len(), "{} -> {}", recommended.len(), strong.len());

        let out = PdfFile::open(recommended, None).unwrap();
        assert_eq!(out.page_count(), 1);
        let img = out.render(0, 842).unwrap().unwrap();
        let px = |x: u32, y: u32| &img.pixels[((y * img.width + x) * 4) as usize..][..3];
        let (cx, cy) = (img.width / 2, img.height / 2);
        assert!(px(cx - 100, cy)[0] > 200 && px(cx - 100, cy)[2] < 80, "still red on the left: {:?}", px(cx - 100, cy));
        assert!(px(cx + 100, cy)[2] > 200 && px(cx + 100, cy)[0] < 80, "still blue on the right: {:?}", px(cx + 100, cy));
    }

    #[test]
    fn small_photos_stay_as_they_are() {
        let photo = PdfFile::open(pdf_from_jpegs(vec![JpegPage { jpeg: fixture("photo.jpg"), width: 60, height: 40 }], PhotoPageSize::A4).unwrap(), None).unwrap();
        let doc = Document::load_mem(&pdf_compress(photo, CompressLevel::Strong).unwrap()).unwrap();
        let images: Vec<_> = doc.objects.values().filter_map(|o| o.as_stream().ok()).filter(|s| s.dict.has(b"Width")).collect();
        assert_eq!(images.len(), 1);
        assert_eq!(images[0].dict.get(b"Width").unwrap().as_i64().unwrap(), 60);
    }

    #[test]
    fn text_links_bookmarks_and_forms_stay() {
        let source = with_bookmark_and_field();
        let pdf = PdfFile::open(source.clone(), None).unwrap();
        let bytes = pdf_compress(pdf.clone(), CompressLevel::Strong).unwrap();
        let out = PdfFile::open(bytes.clone(), None).unwrap();
        assert_eq!(texts(&out), texts(&pdf));
        assert_eq!(out.page_links(0).unwrap().len(), 2);
        assert_eq!(bookmarks_and_fields(bytes, None), bookmarks_and_fields(source, None));

        let paper = PdfFile::open(fixture("tracemonkey.pdf"), None).unwrap();
        let out = PdfFile::open(pdf_compress(paper.clone(), CompressLevel::Recommended).unwrap(), None).unwrap();
        assert_eq!(texts(&out), texts(&paper));
    }

    #[test]
    fn locked_files_stay_locked() {
        let pdf = PdfFile::open(fixture("issue6010_1.pdf"), Some("abc".into())).unwrap();
        let bytes = pdf_compress(pdf, CompressLevel::Recommended).unwrap();
        assert!(matches!(PdfFile::open(bytes.clone(), None), Err(CoreError::PasswordRequired)));
        assert!(PdfFile::open(bytes, Some("abc".into())).unwrap().page_text(0).unwrap().unwrap().contains("Issue 6010"));
    }

    #[test]
    fn matrices_compose_in_pdf_order() {
        // Scale by 2, then move by (10, 0): the move isn't scaled.
        assert_eq!(mul(&[2.0, 0.0, 0.0, 2.0, 0.0, 0.0], &[1.0, 0.0, 0.0, 1.0, 10.0, 0.0]), [2.0, 0.0, 0.0, 2.0, 10.0, 0.0]);
        // Move by (10, 0), then scale by 2: the move is.
        assert_eq!(mul(&[1.0, 0.0, 0.0, 1.0, 10.0, 0.0], &[2.0, 0.0, 0.0, 2.0, 0.0, 0.0]), [2.0, 0.0, 0.0, 2.0, 20.0, 0.0]);
    }
}

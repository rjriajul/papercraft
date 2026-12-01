use chardetng::{EncodingDetector, Iso2022JpDetection, Utf8Detection};
use encoding_rs::{Encoding, UTF_8};

/// Turn a text file's bytes into a string.
/// Handles BOMs (UTF-8/UTF-16), plain UTF-8, and legacy encodings like GBK or Windows-1252.
#[uniffi::export]
pub fn decode_text(bytes: Vec<u8>) -> String {
    let encoding = match Encoding::for_bom(&bytes) {
        Some((enc, _)) => enc,
        None if mostly_utf8(&bytes) => UTF_8,
        None => {
            let mut detector = EncodingDetector::new(Iso2022JpDetection::Allow);
            detector.feed(&bytes, true);
            detector.guess(None, Utf8Detection::Allow)
        }
    };
    // decode() strips the BOM and replaces bad bytes with U+FFFD instead of failing.
    encoding.decode(&bytes).0.into_owned()
}

/// Valid UTF-8, or UTF-8 with a few stray bytes: under one bad byte per ten good non-ASCII ones, so one broken
/// byte in a log doesn't turn every accented letter into mojibake. Legacy encodings make far more bad bytes.
fn mostly_utf8(bytes: &[u8]) -> bool {
    let (mut good, mut bad) = (0, 0);
    for chunk in bytes.utf8_chunks() {
        good += chunk.valid().len() - chunk.valid().bytes().filter(u8::is_ascii).count();
        bad += chunk.invalid().len();
    }
    bad == 0 || bad * 10 < good
}

#[cfg(test)]
mod tests {
    use super::decode_text;
    use encoding_rs::{GBK, WINDOWS_1252};

    #[test]
    fn utf8_with_and_without_bom() {
        assert_eq!(decode_text("héllo".as_bytes().to_vec()), "héllo");
        assert_eq!(decode_text(b"\xEF\xBB\xBFhi".to_vec()), "hi");
    }

    #[test]
    fn utf16le_bom() {
        assert_eq!(decode_text(vec![0xFF, 0xFE, b'h', 0, b'i', 0]), "hi");
    }

    #[test]
    fn legacy_encodings() {
        for (enc, text) in [
            (GBK, "这是一个测试文件，用来检查中文编码是否正确。"),
            (WINDOWS_1252, "Café crème brûlée, naïve façade, déjà vu à la française."),
        ] {
            assert_eq!(decode_text(enc.encode(text).0.into_owned()), text, "{}", enc.name());
        }
    }

    #[test]
    fn one_bad_byte_keeps_utf8() {
        let mut bytes = "Café crème brûlée, déjà vu: ".as_bytes().to_vec();
        bytes.push(0xE9); // a stray Latin-1 é
        assert_eq!(decode_text(bytes), "Café crème brûlée, déjà vu: \u{fffd}");
    }
}

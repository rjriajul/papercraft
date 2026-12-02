use std::cell::OnceCell;

use betteroffice_xlsx::{PngTarget, RenderOptions, SheetId, Workbook};
use xlsx_render::{Align, DrawCmd, GridGeometry, Viewport, viewport_for_used_range};

use super::{Pages, PrintPage, PrintText, bad};
use crate::CoreError;

/// The workbook, and its printed pages once a PDF asks for them.
pub(super) struct Sheets(Workbook, OnceCell<Vec<SheetPrint>>);

/// One printed page of a sheet: the part of the sheet it shows, in pixels at 96 dpi, shrunk by `fit` onto A4 paper.
struct SheetPrint {
    sheet: SheetId,
    part: Viewport,
    landscape: bool,
    fit: f32,
}

/// A4 paper and its half-inch margin, in pixels at 96 dpi.
const A4: (f32, f32) = (793.7, 1122.5);
const MARGIN: f32 = 48.0;
/// The most a sheet shrinks to fit the paper's width; a wider sheet goes on more pages across.
const MIN_FIT: f32 = 0.5;

impl Sheets {
    pub(super) fn open(bytes: &[u8]) -> Result<Self, CoreError> {
        Workbook::open(bytes).map(|book| Self(book, OnceCell::new())).map_err(|e| bad("spreadsheet", e))
    }

    /// Every sheet's used range cut into pages: as wide as the paper once shrunk to fit (landscape when the sheet is
    /// wider than portrait paper), cut between rows and columns, sheet by sheet, down and then across as Excel prints.
    fn prints(&self) -> &[SheetPrint] {
        self.1.get_or_init(|| {
            let model = self.0.model();
            let mut prints = Vec::new();
            for (index, sheet) in model.sheets.iter().enumerate() {
                let grid = GridGeometry::new(sheet, &model.styles);
                let used = viewport_for_used_range(sheet, &model.styles);
                let landscape = used.width > A4.0 - 2.0 * MARGIN;
                let (paper_w, paper_h) = if landscape { (A4.1, A4.0) } else { A4 };
                let fit = ((paper_w - 2.0 * MARGIN) / used.width).clamp(MIN_FIT, 1.0);
                let columns = cuts(used.x, used.width, (paper_w - 2.0 * MARGIN) / fit, |x| grid.col_x(grid.col_at_x(x)));
                let rows = cuts(used.y, used.height, (paper_h - 2.0 * MARGIN) / fit, |y| grid.row_y(grid.row_at_y(y)));
                for &(x, width) in &columns {
                    for &(y, height) in &rows {
                        let part = Viewport { x, y, width, height };
                        prints.push(SheetPrint { sheet: SheetId(index as u32), part, landscape, fit });
                    }
                }
            }
            prints
        })
    }
}

/// `start..start + length` cut into pieces at most `most` long, as (start, length). Each piece ends on the last
/// row or column edge at or before its end, as `edge` finds it, or right at its end when one row or column is longer.
fn cuts(start: f32, length: f32, most: f32, edge: impl Fn(f32) -> f32) -> Vec<(f32, f32)> {
    let end = start + length;
    let mut pieces = Vec::new();
    let mut at = start;
    while end - at > 0.5 && most > 0.0 {
        let mut next = at + most;
        if next >= end {
            next = end;
        } else if edge(next) > at + 1.0 {
            next = edge(next);
        }
        pieces.push((at, next - at));
        at = next;
    }
    pieces
}

impl Pages for Sheets {
    fn page_count(&self) -> Option<u32> {
        Some(self.0.sheet_count() as u32)
    }

    fn page_names(&self) -> Vec<String> {
        (0..self.0.sheet_count() as u32)
            .map(|i| self.0.sheet(SheetId(i)).map(|s| s.name.clone()).unwrap_or_default())
            .collect()
    }

    fn render(&self, index: u32, scale: f32) -> Result<Option<Vec<u8>>, CoreError> {
        if index as usize >= self.0.sheet_count() {
            return Ok(None);
        }
        // Limit: a sheet draws as one picture capped at 4096 px a side, so big sheets are cut; a cell grid view lifts it.
        let options = RenderOptions { scale, max_width: Some(4096), max_height: Some(4096), ..Default::default() };
        self.0
            .render_png(PngTarget::UsedRange { sheet: SheetId(index) }, &options)
            .map(|s| Some(s.bytes))
            .map_err(|e| bad("spreadsheet", e))
    }

    // Limit: no cell text yet; the sheet's cells supply it.
    fn page_text(&self, index: u32) -> Result<Option<String>, CoreError> {
        Ok((index < self.0.sheet_count() as u32).then(String::new))
    }

    fn print_count(&self) -> u32 {
        self.prints().len() as u32
    }

    fn print_page(&self, index: u32, scale: f32) -> Result<Option<PrintPage>, CoreError> {
        let Some(print) = self.prints().get(index as usize) else { return Ok(None) };
        let (sheet, part, fit) = (print.sheet, print.part, print.fit);
        let options = RenderOptions { scale: scale * fit, ..Default::default() };
        let png = self.0.render_png(PngTarget::Viewport { sheet, viewport: part }, &options).map_err(|e| bad("spreadsheet", e))?;
        let list = self.0.display_list_for(sheet, &part).map_err(|e| bad("spreadsheet", e))?;
        // Cell text has no drawn width here, so it is placed by its alignment. Turned and stacked text is left out.
        let words = list.commands.iter().filter_map(|command| match command {
            DrawCmd::Text { x, y, text, font_size, align, rotation_deg: None, stacked: false, ghost: false, .. }
                if !text.trim().is_empty() =>
            {
                Some(PrintText {
                    text: text.to_string(),
                    x: MARGIN + x * fit,
                    baseline: MARGIN + y * fit,
                    width: None,
                    align: match align {
                        Align::Left => 0.0,
                        Align::Center => 0.5,
                        Align::Right => 1.0,
                    },
                    size: font_size * 96.0 / 72.0 * fit,
                })
            }
            _ => None,
        });
        let (width, height) = if print.landscape { (A4.1, A4.0) } else { A4 };
        let image = [MARGIN, MARGIN, part.width * fit, part.height * fit];
        Ok(Some(PrintPage { width, height, png: png.bytes, image, words: words.collect() }))
    }
}

#[cfg(test)]
mod tests {
    use super::cuts;

    #[test]
    fn cuts_end_on_row_edges_and_cut_rows_taller_than_a_page() {
        // Rows every 30 px; pages hold 100 px.
        let edge = |y: f32| (y / 30.0).floor() * 30.0;
        assert_eq!(cuts(0.0, 200.0, 100.0, edge), [(0.0, 90.0), (90.0, 90.0), (180.0, 20.0)]);
        // One 500 px row: cut where the page ends.
        assert_eq!(cuts(0.0, 250.0, 100.0, |_| 0.0), [(0.0, 100.0), (100.0, 100.0), (200.0, 50.0)]);
    }
}

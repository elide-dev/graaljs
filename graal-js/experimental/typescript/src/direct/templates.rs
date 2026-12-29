//! Untagged templates become GraalJS's alternating literal/expression list.
//! Oxc has already cooked escapes. Only changed text needs payload records.
use super::{Lower, MAX_DEPTH, Span};
use oxc_ast::ast::{StringLiteral, TemplateLiteral};

const TEMPLATE_PART: u32 = 67;
const TEMPLATE: u32 = 68;
const COOKED: u32 = 4;
const ESCAPED_STRING: u32 = 5;

impl Lower<'_> {
    fn cooked(&mut self, span: Span, kind: u32, length: usize, units: impl Iterator<Item = u16>) {
        self.emit(TEMPLATE_PART, span, kind, length as u64 + 1);
        let mut word = 0;
        let mut shift = 0;
        for unit in units {
            word |= u64::from(unit) << shift;
            shift += 16;
            if shift == 64 {
                self.emit(TEMPLATE_PART, span, COOKED, word);
                word = 0;
                shift = 0;
            }
        }
        if shift != 0 {
            self.emit(TEMPLATE_PART, span, COOKED, word);
        }
    }

    pub(super) fn escaped_string(&mut self, literal: &StringLiteral<'_>) {
        let value = literal.value;
        self.cooked(
            literal.span,
            ESCAPED_STRING,
            value.len_utf16(),
            value.encode_utf16(),
        );
    }

    pub(super) fn template(&mut self, literal: &TemplateLiteral<'_>, depth: usize) -> Option<()> {
        let count = literal.expressions.len();
        // The translator folds the list into a left-associated concatenation.
        if count > MAX_DEPTH || literal.quasis.len() != count + 1 {
            return None;
        }
        for (i, part) in literal.quasis.iter().enumerate() {
            let (kind, right) = match (i == 0, part.tail) {
                (true, true) => (0, 1),
                (true, false) => (1, 2),
                (false, false) => (2, 2),
                (false, true) => (3, 1),
            };
            // Include the leading backtick or brace and closing ` or ${.
            // This gives even an empty string part a nonempty source span.
            let span = Span::new(part.span.start - 1, part.span.end + right);
            let cooked = part.value.cooked?;
            if cooked.as_str() == Some(part.span.source_text(self.text)) {
                self.emit(TEMPLATE_PART, span, kind, 0);
            } else {
                self.cooked(span, kind, cooked.len_utf16(), cooked.encode_utf16());
            }
            if let Some(expression) = literal.expressions.get(i) {
                self.expression(expression, depth + 1)?;
            }
        }
        if count != 0 {
            self.emit(TEMPLATE, literal.span, count as u32, 0);
        }
        Some(())
    }
}

#[cfg(test)]
mod tests {
    use super::super::{Allocator, Goal, lower};
    use super::{COOKED, ESCAPED_STRING, TEMPLATE, TEMPLATE_PART};

    #[test]
    fn plain_parts_borrow_source_and_escapes_pack_utf16() {
        let arena = Allocator::default();
        let text = r"`a${'\x41bcd'}\u{1f680}`";
        let ops = lower(&arena, text, Goal::Auto).unwrap();
        let records: Vec<_> = ops.iter().map(|op| (op.tag, op.aux, op.bits)).collect();
        assert_eq!(
            &records[..6],
            &[
                (TEMPLATE_PART, 1, 0),
                (TEMPLATE_PART, ESCAPED_STRING, 5),
                (TEMPLATE_PART, COOKED, 0x0064_0063_0062_0041),
                (TEMPLATE_PART, 3, 3),
                (TEMPLATE_PART, COOKED, 0xde80_d83d),
                (TEMPLATE, 1, 0),
            ]
        );
    }
}

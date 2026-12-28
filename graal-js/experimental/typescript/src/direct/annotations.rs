//! Keep simple annotations in one record. A Promise return needs a second
//! record so the decoder can reconstruct nested Oxc spans without rescanning.
use super::*;
use oxc_ast::ast::TSTypeName;

fn primitive(ty: &TSType<'_>) -> Option<u32> {
    match ty {
        TSType::TSNumberKeyword(_) => Some(0),
        TSType::TSStringKeyword(_) => Some(1),
        TSType::TSBooleanKeyword(_) => Some(2),
        TSType::TSVoidKeyword(_) => Some(3),
        _ => None,
    }
}

impl Lower<'_> {
    pub(super) fn annotation(
        &mut self,
        tag: u32,
        annotation: &TSTypeAnnotation<'_>,
        owner: Span,
    ) -> Option<()> {
        let ty = &annotation.type_annotation;
        if let TSType::TSTypeReference(reference) = ty {
            let TSTypeName::IdentifierReference(name) = &reference.type_name else {
                return None;
            };
            if tag != RETURN_TYPE || name.span.source_text(self.text) != "Promise" {
                return None;
            }
            let args = reference.type_arguments.as_ref()?;
            let [argument] = args.params.as_slice() else {
                return None;
            };
            let kind = primitive(argument)?;
            self.emit(
                RETURN_TYPE | (4 << 8),
                annotation.span,
                name.span.start,
                packed(owner),
            );
            self.emit(
                PROMISE_ARGUMENT | (kind << 8),
                args.span,
                name.span.end,
                packed(argument.span()),
            );
        } else {
            self.emit(
                tag | (primitive(ty)? << 8),
                annotation.span,
                ty.span().start,
                packed(owner),
            );
        }
        Some(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn promise_return_spans_preserve_unicode_and_trivia() {
        let arena = Allocator::default();
        for (kind, keyword) in ["number", "string", "boolean", "void"]
            .into_iter()
            .enumerate()
        {
            let args = format!("< /* π */ {keyword} >");
            let ret = format!(": Promise /* 🚀 */ {args}");
            for function in [
                format!("async function f(){ret} {{ return; }}"),
                format!("async (){ret} => 42"),
                format!("function f(){ret} {{ return; }}"),
                format!("(){ret} => 42"),
            ] {
                let text = format!("/* π */ {function}");
                let ops = lower(&arena, &text, Goal::Auto).unwrap();
                let (annotation, argument) = (ops[1], ops[2]);
                assert_eq!(annotation.tag, 11 | (4 << 8));
                assert_eq!(argument.tag, 48 | ((kind as u32) << 8));
                let slice = |start, end| Span::new(start, end).source_text(&text);
                let unpack = |bits: u64| slice((bits >> 32) as u32, bits as u32);
                assert_eq!(unpack(annotation.bits), function);
                assert_eq!(slice(annotation.start, annotation.finish), ret);
                assert_eq!(slice(annotation.aux, argument.aux), "Promise");
                assert_eq!(slice(argument.start, argument.finish), args);
                assert_eq!(argument.finish, annotation.finish);
                assert_eq!(unpack(argument.bits), keyword);
            }
        }
    }

    #[test]
    fn unsupported_generics_fail_without_losing_types() {
        let arena = Allocator::default();
        for text in [
            "async function f(): Promise<unknown> {}",
            "async function f(): Promise<Promise<number>> {}",
            "async function f(): Promise<number, string> {}",
            "async function f(): ns.Promise<number> {}",
            "async function f(): PromiseLike<number> {}",
            "async function f(): Promise {}",
            "async function f(p: Promise<number>) {}",
            "let promise: Promise<boolean>;",
            "async (): Promise<number | string> => 1",
        ] {
            assert_eq!(lower(&arena, text, Goal::Auto).err(), Some(2), "{text}");
        }
    }
}

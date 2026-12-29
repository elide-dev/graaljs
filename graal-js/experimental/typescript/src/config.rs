//! The embedder owns config discovery and inheritance. Decoding a supplied
//! document must never cause host filesystem access from the native library.
use std::path::Path;

use oxc_resolver::{CompilerOptions, TsConfig};

use crate::seam::snapshots::ts_config::{
    StrId, TextId,
    write::{TsConfigWriter, WriteError},
};

pub(super) fn parse(source: &str) -> Result<Vec<u8>, String> {
    // Only the raw fields are exported. The real base directory belongs to
    // the Truffle filesystem and is resolved there, not on the Rust host.
    let path = Path::new("/tsconfig.json");
    let config = TsConfig::parse(true, path, path, source.to_owned())
        .map_err(|error| format!("Invalid tsconfig: {error}"))?;
    if config.extends.is_some() || !config.references.is_empty() {
        return Err("Supply an effective tsconfig without extends or project references".into());
    }
    encode(&config.compiler_options)
}

impl From<WriteError> for String {
    fn from(error: WriteError) -> Self {
        format!("Cannot encode tsconfig: {}", error.kind.name())
    }
}

fn string(writer: &mut TsConfigWriter, text: &str) -> Result<StrId, String> {
    if text.contains('\0') {
        return Err("NUL in tsconfig string".into());
    }
    Ok(writer.string(text)?)
}

fn text_row(writer: &mut TsConfigWriter, text: &str) -> Result<TextId, String> {
    let value = string(writer, text)?;
    Ok(writer.add_text(value)?)
}

fn encode(options: &CompilerOptions) -> Result<Vec<u8>, String> {
    let mut writer = TsConfigWriter::new();
    let base = options
        .base_url
        .as_ref()
        .map(|path| string(&mut writer, &path.to_string_lossy()))
        .transpose()?;
    let jsx = options.jsx_import_source.as_deref().unwrap_or("react");
    if jsx.is_empty() {
        return Err("Expected a nonempty jsxImportSource".into());
    }
    let jsx = string(&mut writer, jsx)?;
    let mut paths = Vec::new();
    if let Some(mappings) = options.paths.as_deref() {
        for (pattern, targets) in mappings {
            let pattern = string(&mut writer, pattern)?;
            let targets = targets
                .iter()
                .map(|target| text_row(&mut writer, &target.to_string_lossy()))
                .collect::<Result<Vec<_>, _>>()?;
            paths.push(writer.add_mapping(pattern, &targets)?);
        }
    }
    let mut suffixes = Vec::new();
    if let Some(values) = &options.module_suffixes {
        for suffix in values {
            suffixes.push(text_row(&mut writer, suffix)?);
        }
    }
    let root = writer.add_options(
        options.verbatim_module_syntax.unwrap_or(false),
        base,
        jsx,
        &paths,
        &suffixes,
    )?;
    // The shared free entry point owns a boxed byte slice, including for diagnostics.
    Ok(writer.finish(root)?.as_bytes().to_vec())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn oxc_decodes_jsonc_without_resolving_the_host_filesystem() {
        let input = r#"{
            // Deliberately preserve order and UTF-8.
            "compilerOptions": {
                "verbatimModuleSyntax": true, "baseUrl": "π",
                "paths": {"z": ["./z"], "a": ["./a", "./b"]},
                "moduleSuffixes": [".x", ""],
                "jsxImportSource": "preact",
                "noEmit": true,
            },
        }"#;
        use crate::seam::snapshots::ts_config::{Root, TsConfig};
        let bytes = parse(input).unwrap();
        let frame = TsConfig::validate(&bytes).unwrap();
        let Root::Options(options) = frame.root();
        assert!(options.verbatim());
        assert_eq!(options.base_url(), Some("π"));
        assert_eq!(options.jsx_import_source(), "preact");
        let mut paths = options.paths();
        let z = paths.next().unwrap();
        assert_eq!(z.pattern(), "z");
        assert!(z.targets().map(|row| row.value()).eq(["./z"]));
        let a = paths.next().unwrap();
        assert_eq!(a.pattern(), "a");
        assert!(a.targets().map(|row| row.value()).eq(["./a", "./b"]));
        assert_eq!(paths.len(), 0);
        assert!(options.suffixes().map(|row| row.value()).eq([".x", ""]));
        assert_eq!(
            parse("{}").unwrap(),
            parse(r#"{"compilerOptions":{"jsxImportSource":"react"}}"#).unwrap()
        );
        assert_eq!(
            parse("\u{feff}{}").unwrap(),
            parse(r#"{"compilerOptions": {"baseUrl": null}}"#).unwrap()
        );
        for invalid in [
            r#"{"extends":"./missing.json"}"#,
            r#"{"references":[{"path":"../project"}]}"#,
            r#"{"compilerOptions":{"paths":{"k":true}}}"#,
            r#"{"compilerOptions":{"baseUrl":"\u0000"}}"#,
            r#"{"compilerOptions":{"jsxImportSource":""}}"#,
            r#"{"compilerOptions":{"jsxImportSource":"x\u0000y"}}"#,
            r#"{"compilerOptions":{"jsxImportSource":42}}"#,
            r#"{"compilerOptions":{"verbatimModuleSyntax":"false"}}"#,
            "{",
        ] {
            assert!(parse(invalid).is_err(), "{invalid}");
        }
    }
}

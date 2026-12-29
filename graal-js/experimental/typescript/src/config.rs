//! The embedder owns config discovery and inheritance. Decoding a supplied
//! document must never cause host filesystem access from the native library.
use std::path::Path;

use oxc_resolver::{CompilerOptions, TsConfig};

use crate::word;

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

fn string(out: &mut Vec<u8>, text: &str) -> Result<(), String> {
    if text.contains('\0') {
        return Err("NUL in tsconfig string".into());
    }
    word(out, text.len() as u32);
    out.extend_from_slice(text.as_bytes());
    Ok(())
}

fn encode(options: &CompilerOptions) -> Result<Vec<u8>, String> {
    let mut out = Vec::new();
    word(
        &mut out,
        u32::from(options.verbatim_module_syntax.unwrap_or(false)),
    );
    if let Some(base) = &options.base_url {
        string(&mut out, &base.to_string_lossy())?;
    } else {
        word(&mut out, u32::MAX);
    }
    let paths = options.paths.as_deref();
    word(&mut out, paths.map_or(0, |p| p.len() as u32));
    if let Some(paths) = paths {
        for (pattern, targets) in paths {
            string(&mut out, pattern)?;
            word(&mut out, targets.len() as u32);
            for target in targets {
                string(&mut out, &target.to_string_lossy())?;
            }
        }
    }
    if let Some(suffixes) = &options.module_suffixes {
        word(&mut out, suffixes.len() as u32);
        for suffix in suffixes {
            string(&mut out, suffix)?;
        }
    } else {
        word(&mut out, u32::MAX);
    }
    let jsx_import_source = options.jsx_import_source.as_deref().unwrap_or("react");
    if jsx_import_source.is_empty() {
        return Err("Expected a nonempty jsxImportSource".into());
    }
    string(&mut out, jsx_import_source)?;
    Ok(out)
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
        let mut expected = Vec::new();
        for part in [
            &[1, 2][..],
            &[2, 1],
            &[1, 3],
            &[1],
            &[2, 3],
            &[3],
            &[2, 2],
            &[0],
            &[6],
        ]
        .into_iter()
        .zip(["π", "z", "./z", "a", "./a", "./b", ".x", "", "preact"])
        {
            for &value in part.0 {
                word(&mut expected, value);
            }
            expected.extend_from_slice(part.1.as_bytes());
        }
        assert_eq!(parse(input).unwrap(), expected);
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

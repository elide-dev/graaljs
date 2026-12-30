/*
 * Copyright (c) 2016, 2026, Oracle and/or its affiliates. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * The Universal Permissive License (UPL), Version 1.0
 *
 * Subject to the condition set forth below, permission is hereby granted to any
 * person obtaining a copy of this software, associated documentation and/or
 * data (collectively the "Software"), free of charge and under any and all
 * copyright rights in the Software, and any and all patent rights owned or
 * freely licensable by each licensor hereunder covering either (i) the
 * unmodified Software as contributed to or provided by such licensor, or (ii)
 * the Larger Works (as defined below), to deal in both
 *
 * (a) the Software, and
 *
 * (b) any piece of software and/or hardware listed in the lrgrwrks.txt file if
 * one is included with the Software each a "Larger Work" to which the Software
 * is contributed by such licensors),
 *
 * without restriction, including without limitation the rights to copy, create
 * derivative works of, display, perform, and distribute the Software and make,
 * use, sell, offer for sale, import, export, have made, and have sold the
 * Software and the Larger Work(s), and to sublicense the foregoing rights on
 * either these or other terms.
 *
 * This license is subject to the following condition:
 *
 * The above copyright notice and either this complete permission notice or at a
 * minimum a reference to the UPL must be included in all copies or substantial
 * portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
package com.oracle.truffle.js.test.parser;

import static com.oracle.truffle.js.test.parser.ParserTest.assertPresent;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import java.util.List;
import java.util.Map;

import org.jspecify.annotations.Nullable;
import org.junit.Test;

import com.oracle.js.parser.ErrorManager;
import com.oracle.js.parser.Parser;
import com.oracle.js.parser.ParserException;
import com.oracle.js.parser.ScriptEnvironment;
import com.oracle.js.parser.Source;
import com.oracle.js.parser.ir.IdentNode;
import com.oracle.js.parser.ir.ImportClauseNode;
import com.oracle.js.parser.ir.ImportNode;
import com.oracle.js.parser.ir.ImportSpecifierNode;
import com.oracle.js.parser.ir.Module;
import com.oracle.js.parser.ir.Module.ImportEntry;
import com.oracle.js.parser.ir.Module.ImportPhase;
import com.oracle.js.parser.ir.Module.ModuleRequest;
import com.oracle.js.parser.ir.NameSpaceImportNode;
import com.oracle.truffle.api.strings.TruffleString;
import com.oracle.truffle.js.runtime.Strings;

public class ImportParserTest {

    public static final TruffleString FOO = Strings.constant("foo");
    public static final TruffleString BAR = Strings.constant("bar");
    public static final TruffleString BAZ = Strings.constant("baz");
    public static final TruffleString XYZ = Strings.constant("xyz");
    public static final TruffleString DEFAULT = Strings.constant("default");

    private static Module parseModule(String code) {
        return parseModule(code, null);
    }

    private static Module parseModule(String code, @Nullable Boolean sourcePhaseImports) {
        return parseModule(code, sourcePhaseImports, ScriptEnvironment.ES_2020);
    }

    private static Module parseModule(String code, @Nullable Boolean sourcePhaseImports, int ecmaScriptVersion) {
        ScriptEnvironment.Builder envBuilder = ScriptEnvironment.builder().strict(true).ecmaScriptVersion(ecmaScriptVersion).importAttributes(true);
        if (sourcePhaseImports != null) {
            envBuilder.sourcePhaseImports(sourcePhaseImports);
        }
        Parser parser = new Parser(envBuilder.build(), Source.sourceFor("name", code), new ErrorManager.ThrowErrorManager());
        var parsed = assertPresent(parser.parseModule("moduleName"));
        return assertPresent(parsed.getModule());
    }

    private static ImportNode singleImport(Module module) {
        List<ImportNode> imports = assertPresent(module.getImports());
        assertEquals(1, imports.size());
        return imports.get(0);
    }

    @Test
    public void testDefault() {
        String code = "import bar from \"foo\";";
        ImportNode importNode = singleImport(parseModule(code));
        ImportClauseNode clause = assertPresent(importNode.getImportClause());
        IdentNode ident = assertPresent(clause.getDefaultBinding());
        assertEquals(BAR, ident.getNameTS());
        assertEquals(FOO, importNode.getModuleSpecifier().getValue());
    }

    @Test
    public void testDefaultAndNamedSpecifiers() {
        String code = "import foo, {bar} from \"foo\";";
        ImportNode importNode = singleImport(parseModule(code));
        ImportClauseNode clause = assertPresent(importNode.getImportClause());
        IdentNode ident = assertPresent(clause.getDefaultBinding());
        assertEquals(FOO, ident.getNameTS());
        List<ImportSpecifierNode> specifiers = assertPresent(clause.getNamedImports()).getImportSpecifiers();
        assertEquals(1, specifiers.size());
        ImportSpecifierNode specifier = specifiers.get(0);
        assertEquals(BAR, specifier.getBindingIdentifier().getNameTS());
        assertEquals(FOO, importNode.getModuleSpecifier().getValue());
    }

    @Test
    public void testDefaultAndNamespaceSpecifiers() {
        String code = "import foo, * as bar from \"foo\";";
        ImportNode importNode = singleImport(parseModule(code));
        ImportClauseNode clause = assertPresent(importNode.getImportClause());
        IdentNode ident = assertPresent(clause.getDefaultBinding());
        assertEquals(FOO, ident.getNameTS());
        NameSpaceImportNode namespace = clause.getNameSpaceImport();
        assertEquals(BAR, assertPresent(namespace).getBindingIdentifier().getNameTS());
        assertEquals(FOO, importNode.getModuleSpecifier().getValue());
    }

    @Test
    public void testDefaultAs() {
        String code = "import {default as foo} from \"foo\";";
        ImportNode importNode = singleImport(parseModule(code));
        ImportClauseNode clause = assertPresent(importNode.getImportClause());
        List<ImportSpecifierNode> specifiers = assertPresent(clause.getNamedImports()).getImportSpecifiers();
        assertEquals(1, specifiers.size());
        ImportSpecifierNode specifier = specifiers.get(0);
        assertEquals(FOO, specifier.getBindingIdentifier().getNameTS());
        assertEquals(DEFAULT, assertPresent(specifier.getIdentifier()).getPropertyNameTS());
        assertEquals(FOO, importNode.getModuleSpecifier().getValue());
    }

    @Test
    public void testModule() {
        String code = "import \"foo\";";
        ImportNode importNode = singleImport(parseModule(code));
        assertEquals(FOO, importNode.getModuleSpecifier().getValue());
    }

    @Test
    public void testNamedAsSpecifier() {
        String code = "import {bar as baz} from \"foo\";";
        ImportNode importNode = singleImport(parseModule(code));
        ImportClauseNode clause = assertPresent(importNode.getImportClause());
        List<ImportSpecifierNode> specifiers = assertPresent(clause.getNamedImports()).getImportSpecifiers();
        assertEquals(1, specifiers.size());
        ImportSpecifierNode specifier = specifiers.get(0);
        assertEquals(BAZ, specifier.getBindingIdentifier().getNameTS());
        assertEquals(BAR, assertPresent(specifier.getIdentifier()).getPropertyNameTS());
        assertEquals(FOO, importNode.getModuleSpecifier().getValue());
    }

    @Test
    public void testNamedAsSpecifiers() {
        String code = "import {bar as baz, xyz} from \"foo\";";
        ImportNode importNode = singleImport(parseModule(code));
        ImportClauseNode clause = assertPresent(importNode.getImportClause());
        List<ImportSpecifierNode> specifiers = assertPresent(clause.getNamedImports()).getImportSpecifiers();
        assertEquals(2, specifiers.size());

        ImportSpecifierNode specifier = specifiers.get(0);
        assertEquals(BAZ, specifier.getBindingIdentifier().getNameTS());
        assertEquals(BAR, assertPresent(specifier.getIdentifier()).getPropertyNameTS());

        specifier = specifiers.get(1);
        assertEquals(XYZ, specifier.getBindingIdentifier().getNameTS());

        assertEquals(FOO, importNode.getModuleSpecifier().getValue());
    }

    @Test
    public void testNamedEmpty() {
        String code = "import {} from \"foo\";";
        ImportNode importNode = singleImport(parseModule(code));
        ImportClauseNode clause = assertPresent(importNode.getImportClause());
        List<ImportSpecifierNode> specifiers = assertPresent(clause.getNamedImports()).getImportSpecifiers();
        assertEquals(0, specifiers.size());
        assertEquals(FOO, importNode.getModuleSpecifier().getValue());
    }

    @Test
    public void testNamedSpecifier() {
        String code = "import {bar} from \"foo\";";
        ImportNode importNode = singleImport(parseModule(code));
        ImportClauseNode clause = assertPresent(importNode.getImportClause());
        List<ImportSpecifierNode> specifiers = assertPresent(clause.getNamedImports()).getImportSpecifiers();
        assertEquals(1, specifiers.size());
        ImportSpecifierNode specifier = specifiers.get(0);
        assertEquals(BAR, specifier.getBindingIdentifier().getNameTS());
        assertEquals(FOO, importNode.getModuleSpecifier().getValue());
    }

    @Test
    public void testNamedSpecifiers() {
        String code = "import {bar, baz} from \"foo\";";
        ImportNode importNode = singleImport(parseModule(code));
        ImportClauseNode clause = assertPresent(importNode.getImportClause());
        List<ImportSpecifierNode> specifiers = assertPresent(clause.getNamedImports()).getImportSpecifiers();
        assertEquals(2, specifiers.size());

        ImportSpecifierNode specifier = specifiers.get(0);
        assertEquals(BAR, specifier.getBindingIdentifier().getNameTS());

        specifier = specifiers.get(1);
        assertEquals(BAZ, specifier.getBindingIdentifier().getNameTS());

        assertEquals(FOO, importNode.getModuleSpecifier().getValue());
    }

    @Test
    public void testNamespaceSpecifier() {
        String code = "import * as foo from \"foo\";";
        ImportNode importNode = singleImport(parseModule(code));
        NameSpaceImportNode namespace = assertPresent(importNode.getImportClause()).getNameSpaceImport();
        assertEquals(FOO, assertPresent(namespace).getBindingIdentifier().getNameTS());
        assertEquals(FOO, importNode.getModuleSpecifier().getValue());
    }

    @Test
    public void testImportNamedWithAttributes() {
        String code = """
                        import {bar} from "foo" with {type: "json"};
                        """;
        Module module = parseModule(code);
        Map<TruffleString, TruffleString> expectedAttributes = Map.of(Strings.fromJavaString("type"), Strings.fromJavaString("json"));

        ImportNode importNode = singleImport(module);

        assertEquals(FOO, importNode.getModuleSpecifier().getValue());
        ImportClauseNode clause = assertPresent(importNode.getImportClause());
        List<ImportSpecifierNode> specifiers = assertPresent(clause.getNamedImports()).getImportSpecifiers();
        assertEquals(1, specifiers.size());
        ImportSpecifierNode specifier = specifiers.get(0);
        assertEquals(BAR, specifier.getBindingIdentifier().getNameTS());

        assertEquals(importNode.toString(), expectedAttributes.size(), importNode.getAttributes().size());
        assertEquals(importNode.toString(), expectedAttributes, importNode.getAttributes());

        assertEquals(1, module.getImportEntries().size());
        ImportEntry importEntry = module.getImportEntries().get(0);
        var request = assertPresent(importEntry.getModuleRequest());
        assertEquals(importEntry.toString(), expectedAttributes.size(), request.attributes().size());
        assertEquals(importEntry.toString(), expectedAttributes, request.attributes());
    }

    @Test
    public void testImportNamespaceWithAttributes() {
        String code = """
                        import * as bar from "foo" with {type: "json"};
                        """;
        Module module = parseModule(code);
        Map<TruffleString, TruffleString> expectedAttributes = Map.of(Strings.fromJavaString("type"), Strings.fromJavaString("json"));

        ImportNode importNode = singleImport(module);

        assertEquals(FOO, importNode.getModuleSpecifier().getValue());
        ImportClauseNode clause = assertPresent(importNode.getImportClause());
        NameSpaceImportNode nameSpaceImport = clause.getNameSpaceImport();
        assertEquals(BAR, assertPresent(nameSpaceImport).getBindingIdentifier().getNameTS());

        assertEquals(importNode.toString(), expectedAttributes.size(), importNode.getAttributes().size());
        assertEquals(importNode.toString(), expectedAttributes, importNode.getAttributes());

        assertEquals(1, module.getImportEntries().size());
        ImportEntry importEntry = module.getImportEntries().get(0);
        var request = assertPresent(importEntry.getModuleRequest());
        assertEquals(importEntry.toString(), expectedAttributes.size(), request.attributes().size());
        assertEquals(importEntry.toString(), expectedAttributes, request.attributes());
    }

    @Test
    public void testRequestedModulesDeduplicated() {
        Module module = parseModule("""
                        import {foo as firstFoo} from "foo";
                        import {bar as secondFoo} from "foo";
                        import json from "bar" with {type: "json"};
                        import text from "bar" with {type: "text"};
                        """);

        List<ModuleRequest> requestedModules = module.getRequestedModules();
        assertEquals(3, requestedModules.size());

        ModuleRequest request0 = requestedModules.get(0);
        assertEquals(FOO, request0.specifier());
        assertEquals(Map.of(), request0.attributes());
        assertEquals(ImportPhase.Evaluation, request0.phase());

        ModuleRequest request1 = requestedModules.get(1);
        assertEquals(BAR, request1.specifier());
        assertEquals(Map.of(Strings.fromJavaString("type"), Strings.fromJavaString("json")), request1.attributes());
        assertEquals(ImportPhase.Evaluation, request1.phase());

        ModuleRequest request2 = requestedModules.get(2);
        assertEquals(BAR, request2.specifier());
        assertEquals(Map.of(Strings.fromJavaString("type"), Strings.fromJavaString("text")), request2.attributes());
        assertEquals(ImportPhase.Evaluation, request2.phase());
    }

    /** The source import modifier must be spelled without Unicode escapes. */
    @Test
    public void testEscapedSourceImportModifier() {
        for (String modifier : List.of("sour\\u0063e", "\\u0073ource", "sour\\u{63}e")) {
            assertThrows(ParserException.class, () -> parseModule("import " + modifier + " bar from 'foo';", true));
        }
    }

    /** The defer import modifier must be spelled without Unicode escapes. */
    @Test
    public void testEscapedDeferImportModifier() {
        for (String modifier : List.of("de\\u0066er", "\\u0064efer", "de\\u{66}er")) {
            assertThrows(ParserException.class, () -> parseModule("import " + modifier + " * as bar from 'foo';", true, ScriptEnvironment.ES_STAGING));
        }
    }

    /** Unescaped modifiers must still produce source- and defer-phase import requests. */
    @Test
    public void testUnescapedImportModifiers() {
        Module source = parseModule("import source bar from 'foo';", true);
        assertEquals(ImportPhase.Source, assertPresent(source.getImportEntries().get(0).getModuleRequest()).phase());
        assertEquals(BAR, source.getImportEntries().get(0).getLocalName());

        Module defer = parseModule("import defer * as bar from 'foo';", true, ScriptEnvironment.ES_STAGING);
        assertEquals(ImportPhase.Defer, assertPresent(defer.getImportEntries().get(0).getModuleRequest()).phase());
        assertEquals(BAR, defer.getImportEntries().get(0).getLocalName());
    }

    /** Escapes remain valid in default binding names, even when their decoded name is a modifier. */
    @Test
    public void testEscapedDefaultImportBindings() {
        for (String[] binding : List.of(new String[]{"sour\\u0063e", "source"}, new String[]{"de\\u0066er", "defer"})) {
            for (boolean sourcePhaseImports : new boolean[]{false, true}) {
                Module module = parseModule("import " + binding[0] + " from 'foo';", sourcePhaseImports, ScriptEnvironment.ES_STAGING);
                ImportEntry entry = module.getImportEntries().get(0);
                assertEquals(ImportPhase.Evaluation, assertPresent(entry.getModuleRequest()).phase());
                assertEquals(DEFAULT, entry.getImportName());
                assertEquals(Strings.fromJavaString(binding[1]), entry.getLocalName());

                Module namespace = parseModule("import " + binding[0] + ", * as bar from 'foo';", sourcePhaseImports, ScriptEnvironment.ES_STAGING);
                assertEquals(2, namespace.getImportEntries().size());
                for (ImportEntry namespaceEntry : namespace.getImportEntries()) {
                    assertEquals(ImportPhase.Evaluation, assertPresent(namespaceEntry.getModuleRequest()).phase());
                }
            }
        }
    }

    @Test
    public void testRequestedModulesDistinguishImportPhases() {
        Module module = parseModule("""
                        import source firstSource from "foo";
                        import source secondSource from "foo";
                        import {bar as evaluationBinding} from "foo";
                        """, true);

        List<ModuleRequest> requestedModules = module.getRequestedModules();
        assertEquals(2, requestedModules.size());

        ModuleRequest request0 = requestedModules.get(0);
        assertEquals(FOO, request0.specifier());
        assertEquals(ImportPhase.Source, request0.phase());

        ModuleRequest request1 = requestedModules.get(1);
        assertEquals(FOO, request1.specifier());
        assertEquals(ImportPhase.Evaluation, request1.phase());
    }
}

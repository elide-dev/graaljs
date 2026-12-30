/*
 * Copyright (c) 2024, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.truffle.js.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.Map;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.Value;
import org.graalvm.polyglot.io.IOAccess;
import org.junit.Test;

import com.oracle.js.parser.ir.Module;
import com.oracle.js.parser.ir.Module.ImportPhase;
import com.oracle.js.parser.ir.Module.ModuleRequest;
import com.oracle.truffle.api.strings.TruffleString;
import com.oracle.truffle.js.lang.JavaScriptLanguage;
import com.oracle.truffle.js.runtime.Strings;
import com.oracle.truffle.js.runtime.objects.DefaultESModuleLoader;
import com.oracle.truffle.js.runtime.objects.SyntheticModuleRecord;
import com.oracle.truffle.js.test.polyglot.MockFileSystem;

public class ModuleTest {

    @Test
    public void testOptionalModuleMetadata() {
        var module = new Module(List.of(), List.of(), List.of(), List.of(), List.of(), null, null);
        assertNull(module.getImports());
        assertNull(module.getExports());

        try (Context context = JSTest.newContextBuilder().build()) {
            var js = JavaScriptLanguage.getJSRealm(context).getContext();
            var source = com.oracle.truffle.api.source.Source.newBuilder("js", "", "synthetic.mjs").build();
            var exports = List.of(Strings.DEFAULT);
            var shared = SyntheticModuleRecord.SharedData.fromExportNames(exports);
            assertNull(new SyntheticModuleRecord(js, source, null, exports, record -> {
            }).getHostDefined());
            assertNull(new SyntheticModuleRecord(js, source, null, shared, record -> {
            }).getHostDefined());
        }
    }

    @Test
    public void testLoaderImportAttributes() {
        var locale = Strings.constant("locale");
        var accepted = Map.of(Strings.TYPE, Strings.JSON, locale, Strings.constant("fr"));
        var request = ModuleRequest.create(Strings.constant("app:messages"), accepted, ImportPhase.Defer);
        for (boolean enabled : new boolean[]{true, false}) {
            try (Context context = JSTest.newContextBuilder().option("js.import-attributes", Boolean.toString(enabled)).build()) {
                var realm = JavaScriptLanguage.getJSRealm(context);
                var js = realm.getContext();
                var loader = new DefaultESModuleLoader(realm) {
                    @Override
                    public boolean supportsImportAttribute(TruffleString key) {
                        assertTrue(enabled);
                        return locale.equals(key);
                    }
                };
                var ordinary = DefaultESModuleLoader.filterSupportedImportAttributes(js, request);
                assertEquals(enabled ? Map.of(Strings.TYPE, Strings.JSON) : Map.of(), ordinary.attributes());
                assertEquals(ImportPhase.Defer, ordinary.phase());
                assertSame(request.specifier(), ordinary.specifier());
                var custom = DefaultESModuleLoader.filterSupportedImportAttributes(js, request, loader);
                if (enabled) {
                    assertSame(request, custom);
                } else {
                    assertTrue(custom.attributes().isEmpty());
                }
                assertEquals(accepted, request.attributes());
            }
        }
    }

    @Test
    public void testModuleGlobalLexicalBindings() {
        try (Context context = JSTest.newContextBuilder().build()) {
            context.eval("js", "let fromScript = 41; const step = 1; const shadowed = 'script'; globalThis.fromGlobal = 42;");
            context.eval(Source.newBuilder("js", """
                            const shadowed = 'module';
                            globalThis.types = [typeof fromScript, typeof fromGlobal, typeof missing].join();
                            fromScript += step;
                            globalThis.result = [fromScript, fromGlobal, shadowed].join();
                            """, "read.mjs").buildLiteral());
            assertEquals("number,number,undefined", context.eval("js", "types").asString());
            assertEquals("42,42,module", context.eval("js", "result").asString());
            assertEquals("42,script,false", context.eval("js", "[fromScript, shadowed, Object.hasOwn(globalThis, 'fromScript')].join()").asString());
        }
    }

    @Test
    public void testModuleClosureSeesLaterScriptBinding() {
        try (Context context = JSTest.newContextBuilder().build()) {
            context.eval("js", "globalThis.value = 1;");
            context.eval(Source.newBuilder("js", "globalThis.readValue = () => value;", "closure.mjs").buildLiteral());
            assertEquals(1, context.eval("js", "readValue()").asInt());
            context.eval("js", "const value = 2;");
            assertEquals(2, context.eval("js", "readValue()").asInt());
            assertEquals(1, context.eval("js", "globalThis.value").asInt());
        }
    }

    @Test
    public void testImportFromVirtualFileSystem() {
        Map<String, String> modules = Map.of("other.mjs", "export default 42;");
        try (Context context = JSTest.newContextBuilder().allowIO(IOAccess.newBuilder().fileSystem(new MockFileSystem(modules)).build()).build()) {
            Value result;
            result = context.eval(Source.newBuilder("js", "import answer from '/other.mjs'; answer;", "test1.mjs").buildLiteral());
            assertTrue(result.isNumber());
            assertEquals(42, result.asInt());
            result = context.eval(Source.newBuilder("js", "import answer from './other.mjs'; answer;", "test2.mjs").buildLiteral());
            assertTrue(result.isNumber());
            assertEquals(42, result.asInt());
            result = context.eval(Source.newBuilder("js", "import answer from 'other.mjs'; answer;", "test3.mjs").buildLiteral());
            assertTrue(result.isNumber());
            assertEquals(42, result.asInt());
        }
    }

    @Test
    public void testFailedAsyncCycleDependency() {
        Map<String, String> modules = Map.of(
                        "root.mjs", "import './member.mjs'; await Promise.reject(globalThis.failure);",
                        "member.mjs", "import './root.mjs';",
                        "consumer.mjs", "import './member.mjs';");
        try (Context context = JSTest.newContextBuilder().allowIO(IOAccess.newBuilder().fileSystem(new MockFileSystem(modules)).build()).build()) {
            context.eval("js", """
                            globalThis.failure = new Error('failed cycle');
                            globalThis.rejections = [];
                            import('./root.mjs').catch(error => rejections.push(error));
                            """);
            // The member itself completed, but its cycle root rejected during async evaluation.
            context.eval("js", "import('./consumer.mjs').catch(error => rejections.push(error));");
            assertTrue(context.eval("js", "rejections.length === 2 && rejections.every(error => error === failure)").asBoolean());
        }
    }

    @Test
    public void testReadModuleImportBinding() {
        Map<String, String> modules = Map.of(
                        "module1.mjs", """
                                        import {a, getb, getc} from 'module2.mjs';
                                        export var b = 20;
                                        export let c = 20;
                                        var passed = a + b === 42 && a + getb() === 42 && a + getc() === 42;
                                        export var result = passed;
                                        """,
                        "module2.mjs", """
                                        import {b, c} from 'module1.mjs';
                                        export let a = 22;
                                        export function getb() { return b; }
                                        export function getc() { return c; }
                                        var passed = getb() === undefined && a === 22;
                                        try { getc(); passed = false; } catch (e) { passed &= e instanceof ReferenceError }
                                        if (!passed) throw new Error('fail');
                                        """);
        try (Context context = JSTest.newContextBuilder().allowIO(IOAccess.newBuilder().fileSystem(new MockFileSystem(modules)).build()).build()) {
            Value result = context.eval(Source.newBuilder("js", "import { result } from 'module1.mjs'; result;", "test.mjs").buildLiteral());
            assertTrue(result.isBoolean());
            assertTrue(result.asBoolean());
        }
    }

    @Test
    public void testLiteralSource() {
        try (Context context = JSTest.newContextBuilder().allowIO(IOAccess.NONE).build()) {
            context.eval(Source.newBuilder("js", "export default 42;", "test1.mjs").buildLiteral());
        }
        try (Context context = JSTest.newContextBuilder().allowIO(IOAccess.ALL).build()) {
            context.eval(Source.newBuilder("js", "export default 42;", "test1.mjs").buildLiteral());
        }
    }

    @Test
    public void testDynamicImportFromVirtualFileSystem() throws IOException {
        Map<String, String> modules = Map.of("other.mjs", "export const answer = 42;");
        try (ByteArrayOutputStream out = new ByteArrayOutputStream();
                        Context context = JSTest.newContextBuilder().allowIO(IOAccess.newBuilder().fileSystem(new MockFileSystem(modules)).build()).out(out).build()) {
            context.eval(Source.newBuilder("js", "import('other.mjs').then(({answer}) => console.log(answer));", "test1.mjs").buildLiteral());
            assertEquals("42", out.toString().trim());
        }
    }

    @Test
    public void testLoadFromVirtualFileSystem() {
        Map<String, String> modules = Map.of("other.js", "var answer = 42;");
        try (Context context = JSTest.newContextBuilder().allowIO(IOAccess.newBuilder().fileSystem(new MockFileSystem(modules)).build()).build()) {
            Value result = context.eval(Source.newBuilder("js", "load('other.js'); answer;", "test1.mjs").buildLiteral());
            assertTrue(result.isNumber());
            assertEquals(42, result.asInt());
        }
    }

    @Test
    public void testImportWithoutIOPermission() {
        try (Context context = JSTest.newContextBuilder().allowIO(IOAccess.NONE).build()) {
            context.eval(Source.newBuilder("js", "export default 42;", "other.mjs").buildLiteral());
            Value result = context.eval(Source.newBuilder("js", "import answer from 'other.mjs'; answer;", "main.mjs").buildLiteral());
            assertTrue(result.isNumber());
            assertEquals(42, result.asInt());

            try {
                context.eval(Source.newBuilder("js", "import 'non-existent.mjs';", "error.mjs").buildLiteral());
                fail("should have thrown");
            } catch (PolyglotException expected) {
            }
        }
    }

    @Test
    public void testDynamicImportWithoutIOPermission() throws IOException {
        try (ByteArrayOutputStream out = new ByteArrayOutputStream();
                        Context context = JSTest.newContextBuilder().allowIO(IOAccess.NONE).out(out).build()) {
            context.eval(Source.newBuilder("js", "export const answer = 42;", "other.mjs").buildLiteral());
            context.eval(Source.newBuilder("js", "import('other.mjs').then(({answer}) => console.log(answer));", "test1.js").buildLiteral());
            context.eval(Source.newBuilder("js", "import('other.mjs').then(({answer}) => console.log(answer + 1));", "test1.mjs").buildLiteral());
            assertEquals("42\n43", out.toString().trim());
        }
    }

    @Test
    public void testNotCachedModuleSource() {
        Map<String, String> modules = Map.of("test1.mjs", "globalThis.evaluated++;");
        for (boolean cached : new boolean[]{false, true}) {
            try (Context context = JSTest.newContextBuilder().allowIO(IOAccess.newBuilder().fileSystem(new MockFileSystem(modules)).build()).build()) {

                Source initSrc = Source.newBuilder("js", "globalThis.evaluated = 0;", "init.js").buildLiteral();
                Source test1Src = Source.newBuilder("js", new File("./test1.mjs")).content(modules.get("test1.mjs")).cached(cached).buildLiteral();
                Source test2Src = Source.newBuilder("js", "import './test1.mjs';", "test2.mjs").buildLiteral();
                String msg = "cached=" + cached;

                context.eval(initSrc);
                context.eval(test1Src);
                context.eval(test1Src);
                assertEquals(msg, 2, context.getBindings("js").getMember("evaluated").asInt());

                context.eval(test2Src);
                assertEquals(msg, cached ? 2 : 3, context.getBindings("js").getMember("evaluated").asInt());

                context.eval(test2Src);
                assertEquals(msg, cached ? 2 : 3, context.getBindings("js").getMember("evaluated").asInt());
            }
        }
    }
}

/*
 * Copyright (c) 2019, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.truffle.js.test.interop;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.math.BigInteger;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;

import org.graalvm.collections.Pair;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Value;
import org.junit.Test;

import com.oracle.truffle.js.lang.JavaScriptLanguage;
import com.oracle.truffle.js.runtime.BigInt;
import com.oracle.truffle.js.runtime.JSErrorType;
import com.oracle.truffle.js.runtime.JSRuntime;
import com.oracle.truffle.js.test.JSTest;
import com.oracle.truffle.js.test.polyglot.ForeignBigInteger;

public class BigIntTest {

    @Test
    public void testByte() {
        Value value;
        try (Context context = JSTest.newContextBuilder().build()) {
            value = context.eval(JavaScriptLanguage.ID, "-129n");
            assertFalse(value.fitsInByte());

            value = context.eval(JavaScriptLanguage.ID, "-128n");
            assertTrue(value.fitsInByte());
            assertEquals(-128, value.asByte());

            value = context.eval(JavaScriptLanguage.ID, "0n");
            assertTrue(value.fitsInByte());
            assertEquals(0, value.asByte());

            value = context.eval(JavaScriptLanguage.ID, "127n");
            assertTrue(value.fitsInByte());
            assertEquals(127, value.asByte());

            value = context.eval(JavaScriptLanguage.ID, "128n");
            assertFalse(value.fitsInByte());
        }
    }

    @Test
    public void testShort() {
        Value value;
        try (Context context = JSTest.newContextBuilder().build()) {
            value = context.eval(JavaScriptLanguage.ID, "-32769n");
            assertFalse(value.fitsInShort());

            value = context.eval(JavaScriptLanguage.ID, "-32768n");
            assertTrue(value.fitsInShort());
            assertEquals(-32768, value.asShort());

            value = context.eval(JavaScriptLanguage.ID, "0n");
            assertTrue(value.fitsInShort());
            assertEquals(0, value.asShort());

            value = context.eval(JavaScriptLanguage.ID, "32767n");
            assertTrue(value.fitsInShort());
            assertEquals(32767, value.asShort());

            value = context.eval(JavaScriptLanguage.ID, "32768n");
            assertFalse(value.fitsInShort());
        }
    }

    @Test
    public void testInt() {
        Value value;
        try (Context context = JSTest.newContextBuilder().build()) {
            value = context.eval(JavaScriptLanguage.ID, "-2147483649n");
            assertFalse(value.fitsInInt());

            value = context.eval(JavaScriptLanguage.ID, "-2147483648n");
            assertTrue(value.fitsInInt());
            assertEquals(-2147483648, value.asInt());

            value = context.eval(JavaScriptLanguage.ID, "0n");
            assertTrue(value.fitsInInt());
            assertEquals(0, value.asInt());

            value = context.eval(JavaScriptLanguage.ID, "2147483647n");
            assertTrue(value.fitsInInt());
            assertEquals(2147483647, value.asInt());

            value = context.eval(JavaScriptLanguage.ID, "2147483648n");
            assertFalse(value.fitsInInt());
        }
    }

    @Test
    public void testLong() {
        Value value;
        try (Context context = JSTest.newContextBuilder().build()) {
            value = context.eval(JavaScriptLanguage.ID, "-9223372036854775809n");
            assertFalse(value.fitsInLong());

            value = context.eval(JavaScriptLanguage.ID, "-9223372036854775808n");
            assertTrue(value.fitsInLong());
            assertEquals(-9223372036854775808L, value.asLong());

            value = context.eval(JavaScriptLanguage.ID, "0n");
            assertTrue(value.fitsInLong());
            assertEquals(0, value.asLong());

            value = context.eval(JavaScriptLanguage.ID, "9223372036854775807n");
            assertTrue(value.fitsInLong());
            assertEquals(9223372036854775807L, value.asLong());

            value = context.eval(JavaScriptLanguage.ID, "9223372036854775808n");
            assertFalse(value.fitsInLong());
        }
    }

    @Test
    public void testFloat() {
        Value value;
        try (Context context = JSTest.newContextBuilder().build()) {
            value = context.eval(JavaScriptLanguage.ID, "0n");
            assertTrue(value.fitsInFloat());
            assertTrue(0 == value.asFloat());

            value = context.eval(JavaScriptLanguage.ID, "2n**120n");
            assertTrue(value.fitsInFloat());
            assertTrue(Math.pow(2, 120) == value.asFloat());

            value = context.eval(JavaScriptLanguage.ID, "-(2n**120n)");
            assertTrue(value.fitsInFloat());
            assertTrue(-Math.pow(2, 120) == value.asFloat());

            value = context.eval(JavaScriptLanguage.ID, "2n**160n");
            assertFalse(value.fitsInFloat());

            value = context.eval(JavaScriptLanguage.ID, "-(2n**160n)");
            assertFalse(value.fitsInFloat());

            value = context.eval(JavaScriptLanguage.ID, "9223372036854775807n");
            assertFalse(value.fitsInFloat());

            value = context.eval(JavaScriptLanguage.ID, "9223372036854775808n");
            assertTrue(value.fitsInFloat());

            value = context.eval(JavaScriptLanguage.ID, "9223372036854775809n");
            assertFalse(value.fitsInFloat());
        }
    }

    @Test
    public void testDouble() {
        Value value;
        try (Context context = JSTest.newContextBuilder().build()) {
            value = context.eval(JavaScriptLanguage.ID, "0n");
            assertTrue(value.fitsInDouble());
            assertTrue(0 == value.asDouble());

            value = context.eval(JavaScriptLanguage.ID, "2n**1000n");
            assertTrue(value.fitsInDouble());
            assertTrue(Math.pow(2, 1000) == value.asDouble());

            value = context.eval(JavaScriptLanguage.ID, "-(2n**1000n)");
            assertTrue(value.fitsInDouble());
            assertTrue(-Math.pow(2, 1000) == value.asDouble());

            value = context.eval(JavaScriptLanguage.ID, "2n**1100n");
            assertFalse(value.fitsInDouble());

            value = context.eval(JavaScriptLanguage.ID, "-(2n**1100n)");
            assertFalse(value.fitsInDouble());
        }
    }

    @Test
    public void testClearForeignAtSignedLongBoundaries() {
        BigInteger min = BigInteger.valueOf(Long.MIN_VALUE);
        BigInteger max = BigInteger.valueOf(Long.MAX_VALUE);
        BigInteger limit = BigInteger.ONE.shiftLeft(70);
        try (Context context = JSTest.newContextBuilder().build()) {
            Value convert = context.eval(JavaScriptLanguage.ID, "value => BigInt(value)");
            for (BigInteger value : List.of(BigInteger.ZERO, min, max, min.subtract(BigInteger.ONE), max.add(BigInteger.ONE),
                            limit.negate(), limit.subtract(BigInteger.ONE), limit, limit.negate().subtract(BigInteger.ONE))) {
                BigInt foreign = BigInt.fromForeignBigInteger(value);
                BigInt local = foreign.clearForeign();
                assertTrue(foreign.isForeign());
                assertFalse(local.isForeign());
                assertSame(local, local.clearForeign());
                assertArithmeticResult(value, foreign.shiftRight(0));
                assertEquals(value, local.bigIntegerValue());
                assertEquals(value.bitLength() < Long.SIZE, local.fitsInLong());
                if (!local.fitsInLong()) {
                    assertSame(value, local.bigIntegerValue());
                }
                Value converted = convert.execute(new ForeignBigInteger(value));
                assertTrue(isJSBigInt(converted));
                assertEquals(value, converted.asBigInteger());
            }
        }
    }

    private static void assertArithmeticResult(BigInteger expected, BigInt result) {
        assertFalse(result.isForeign());
        assertEquals(expected, result.bigIntegerValue());
        assertEquals(expected.signum(), result.signum());
        assertEquals(expected.bitLength(), result.bitLength());
        assertEquals(expected.bitLength() < Long.SIZE, result.fitsInLong());
        BigInt fromMagnitude = BigInt.fromBigInteger(expected);
        assertEquals(fromMagnitude, result);
        assertEquals(fromMagnitude.hashCode(), result.hashCode());
        assertEquals(0, fromMagnitude.compareTo(result));
    }

    @Test
    public void testMultiplyAddShift() {
        BigInteger signBit = BigInteger.ONE.shiftLeft(63);
        for (BigInteger base : List.of(BigInteger.valueOf(8), signBit, signBit.shiftLeft(1))) {
            for (int delta = -1; delta <= 1; delta++) {
                BigInteger positive = base.add(BigInteger.valueOf(delta));
                for (BigInteger input : List.of(positive, positive.negate())) {
                    BigInteger sum = input.multiply(BigInteger.valueOf(31)).add(BigInteger.valueOf(5));
                    BigInt result = BigInt.fromBigInteger(input).multiplyAdd(BigInt.valueOf(31), BigInt.valueOf(5));
                    assertArithmeticResult(sum, result);
                    assertArithmeticResult(sum.shiftRight(4), result.shiftRight(4));
                    assertArithmeticResult(sum.shiftLeft(4), result.shiftRight(-4));
                }
            }
        }
    }

    @Test
    public void testArithmeticAcrossWordBoundaries() {
        BigInteger signBit = BigInteger.ONE.shiftLeft(63);
        BigInteger limit = BigInteger.ONE.shiftLeft(70);
        for (BigInteger boundary : List.of(BigInteger.ZERO, signBit, signBit.shiftLeft(1), limit.subtract(signBit), limit, limit.shiftLeft(1))) {
            for (int delta = -1; delta <= 1; delta++) {
                BigInteger input = boundary.add(BigInteger.valueOf(delta));
                checkArithmetic(input);
                checkArithmetic(input.negate());
            }
        }
    }

    private static void checkArithmetic(BigInteger input) {
        // Produce an intermediate without relying on a saved BigInteger magnitude.
        BigInt value = BigInt.fromBigInteger(input).multiplyAdd(BigInt.ONE, BigInt.ZERO);
        assertArithmeticResult(input, value);
        assertArithmeticResult(input.negate(), value.negate());
        assertEquals(input.longValue(), value.longValue());
        assertEquals(input.doubleValue(), value.doubleValue(), 0);
        if (input.bitLength() < Long.SIZE) {
            assertEquals(input.longValueExact(), value.longValueExact());
        } else {
            JSTest.assertThrows(value::longValueExact, ArithmeticException.class);
        }
        BigInteger unsigned = input.mod(BigInteger.ONE.shiftLeft(64));
        assertArithmeticResult(unsigned, BigInt.valueOfUnsigned(input.longValue()));
        assertArithmeticResult(unsigned, value.toBigUint64());
        assertArithmeticResult(BigInteger.valueOf(input.longValue()), value.toBigInt64());
        for (BigInteger operand : List.of(BigInteger.valueOf(Long.MIN_VALUE), BigInteger.valueOf(Integer.MIN_VALUE - 1L), BigInteger.valueOf(Integer.MIN_VALUE),
                        BigInteger.valueOf(-31), BigInteger.ONE.negate(), BigInteger.ZERO, BigInteger.ONE, BigInteger.valueOf(31), BigInteger.valueOf(Integer.MAX_VALUE),
                        BigInteger.valueOf(Integer.MAX_VALUE + 1L), BigInteger.valueOf(Long.MAX_VALUE), BigInteger.ONE.shiftLeft(64), BigInteger.ONE.shiftLeft(71))) {
            BigInt other = BigInt.fromBigInteger(operand);
            assertEquals(input.equals(operand), value.equals(other));
            assertEquals(input.compareTo(operand), value.compareTo(other));
            assertEquals(input.compareTo(BigInteger.valueOf(operand.longValue())), value.compareValueTo(operand.longValue()));
            assertArithmeticResult(input.add(operand), value.add(other));
            assertArithmeticResult(input.add(operand), other.add(value));
            assertArithmeticResult(input.subtract(operand), value.subtract(other));
            BigInteger product = input.multiply(operand);
            assertArithmeticResult(product, value.multiply(other));
            assertArithmeticResult(product, other.multiply(value));
            for (BigInteger offset : List.of(BigInteger.valueOf(5), BigInteger.valueOf(Long.MIN_VALUE), BigInteger.valueOf(Long.MAX_VALUE), input)) {
                BigInteger expected = product.add(offset);
                BigInt sum = value.multiplyAdd(other, BigInt.fromBigInteger(offset));
                assertArithmeticResult(expected, sum);
                assertArithmeticResult(expected.shiftRight(4), sum.shiftRightNonNegative(BigInt.valueOf(4)));
            }
        }
        for (int shift : new int[]{-65, -64, -1, 0, 1, 4, 62, 63, 64, 65, 69, 70, 71, 127}) {
            assertArithmeticResult(input.shiftLeft(shift), value.shiftLeft(shift));
            assertArithmeticResult(input.shiftRight(shift), value.shiftRight(shift));
        }
        for (BigInt count : List.of(BigInt.MAX_INT, BigInt.valueOf(1L << 31), BigInt.valueOfUnsigned(Long.MIN_VALUE), BigInt.ONE.shiftLeft(64), BigInt.ONE.shiftLeft(100))) {
            assertArithmeticResult(input.signum() < 0 ? BigInteger.ONE.negate() : BigInteger.ZERO, value.shiftRightNonNegative(count));
        }
    }

    @Test
    public void testShiftedMultiplyAdd() {
        try (Context context = JSTest.newContextBuilder().build()) {
            assertTrue(context.eval(JavaScriptLanguage.ID, """
                            (() => {
                                const big = [1n << 63n, (1n << 63n) + 1n];
                                const small = [8n, 9n];
                                const wideOp = i => (big[i] * 31n + 5n) >> 4n;
                                const smallOp = i => (small[i] * 31n + 5n) >> 4n;
                                const keys = new Map([[17870283321406128128n, 15n], [17870283321406128130n, 17n]]);
                                for (let i = 0; i < 16; i++) {
                                    if (keys.get(wideOp(i & 1)) !== smallOp(i & 1)) return false;
                                }
                                return (wideOp(0) >> -4n) === (big[0] * 31n)
                                    && (-wideOp(0) >> (1n << 64n)) === -1n
                                    && (wideOp(1) << -(1n << 64n)) === 0n
                                    && (0n >> -(1n << 64n)) === 0n;
                            })()
                            """).asBoolean());
            JSTest.assertThrows(() -> context.eval(JavaScriptLanguage.ID, "1n >> -(1n << 64n)"), JSErrorType.RangeError);
        }
    }

    @Test
    public void testBigIntegerEquality() {
        try (Context context = JSTest.newContextBuilder().build()) {
            Value strictlyEqual = context.eval(JavaScriptLanguage.ID, "(function(a, b) { return a === b; })");
            Value looselyEqual = context.eval(JavaScriptLanguage.ID, "(function(a, b) { return a == b; })");
            Value toBigInt = context.eval(JavaScriptLanguage.ID, "(function(value) { return BigInt(value); })");

            for (Pair<String, BigInteger> pair : List.of(
                            Pair.create("0n", BigInteger.valueOf(0)),
                            Pair.create("0", BigInteger.valueOf(0)),

                            Pair.create("2147483647", BigInteger.valueOf(Integer.MAX_VALUE)),
                            Pair.create("-2147483648", BigInteger.valueOf(Integer.MIN_VALUE)),

                            Pair.create("2147483647n", BigInteger.valueOf(Integer.MAX_VALUE)),
                            Pair.create("-2147483648n", BigInteger.valueOf(Integer.MIN_VALUE)),
                            Pair.create("2147483648n", BigInteger.valueOf(Integer.MAX_VALUE + 1L)),
                            Pair.create("-2147483649n", BigInteger.valueOf(Integer.MIN_VALUE - 1L)),

                            Pair.create("9007199254740991", BigInteger.valueOf(JSRuntime.MAX_SAFE_INTEGER_LONG)),
                            Pair.create("-9007199254740991", BigInteger.valueOf(JSRuntime.MIN_SAFE_INTEGER_LONG)),

                            Pair.create("9007199254740991n", BigInteger.valueOf(JSRuntime.MAX_SAFE_INTEGER_LONG)),
                            Pair.create("-9007199254740991n", BigInteger.valueOf(JSRuntime.MIN_SAFE_INTEGER_LONG)),
                            Pair.create("9007199254740992n", BigInteger.valueOf(JSRuntime.MAX_SAFE_INTEGER_LONG + 1L)),
                            Pair.create("-9007199254740992n", BigInteger.valueOf(JSRuntime.MIN_SAFE_INTEGER_LONG - 1L)),

                            Pair.create("9223372036854775807n", BigInteger.valueOf(Long.MAX_VALUE)),
                            Pair.create("-9223372036854775808n", BigInteger.valueOf(Long.MIN_VALUE)),
                            Pair.create("9223372036854775808n", BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.valueOf(1))),
                            Pair.create("-9223372036854775809n", BigInteger.valueOf(Long.MIN_VALUE).subtract(BigInteger.valueOf(1))),

                            Pair.create("2n**1000n", BigInteger.valueOf(2).pow(1000)),
                            Pair.create("-(2n**1000n)", BigInteger.valueOf(2).pow(1000).negate()),
                            Pair.create("2n**1100n", BigInteger.valueOf(2).pow(1100)),
                            Pair.create("-(2n**1100n)", BigInteger.valueOf(2).pow(1100).negate()))) {
                String numericLiteralString = pair.getLeft();
                BigInteger bigInteger = pair.getRight();
                BigInteger bigIntegerCopy = bigInteger.negate().negate();
                String message = pair.toString();

                Value jsValue = context.eval(JavaScriptLanguage.ID, numericLiteralString);

                assertTrue(message, jsValue.fitsInBigInteger());
                assertEquals(message, bigInteger, jsValue.asBigInteger());
                assertEquals(message, bigInteger, jsValue.as(BigInteger.class));

                Value bigIntegerAsValue = context.asValue(bigInteger);
                Value bigIntegerAsJSBigInt = toBigInt.execute(bigInteger);
                assertEquals(message, bigInteger, bigIntegerAsJSBigInt.asBigInteger());

                assertEquals(bigIntegerAsValue.fitsInDouble(), jsValue.fitsInDouble());
                assertEquals(bigIntegerAsValue.fitsInBigInteger(), jsValue.fitsInBigInteger());

                assertTrue(message, strictlyEqual.execute(jsValue, jsValue).asBoolean());
                assertTrue(message, looselyEqual.execute(jsValue, jsValue).asBoolean());

                assertTrue(message, strictlyEqual.execute(bigInteger, bigInteger).asBoolean());
                assertTrue(message, looselyEqual.execute(bigInteger, bigInteger).asBoolean());

                boolean isJSBigInt = isJSBigInt(jsValue);
                boolean sameNumType = !isJSBigInt;
                /*
                 * '===' does not convert the value; a comparison between a numeric value and a host
                 * object always returns false.
                 */
                assertEquals(message, sameNumType, strictlyEqual.execute(jsValue, bigInteger).asBoolean());
                assertEquals(message, sameNumType, strictlyEqual.execute(bigInteger, jsValue).asBoolean());

                /*
                 * '==' applies ToPrimitive conversion to the operands; java.math.BigInteger may be
                 * treated as a JS Number (double) or BigInt value; either way, they will be equal
                 * and fit the same numeric types.
                 */
                assertTrue(message, looselyEqual.execute(jsValue, bigInteger).asBoolean());
                assertTrue(message, looselyEqual.execute(bigInteger, jsValue).asBoolean());

                /*
                 * '===' returns false because java.math.BigInteger objects currently are not
                 * treated as primitive values but as host objects (that are also Number and fit in
                 * BigInteger), and therefore compared using isIdentical semantics.
                 */
                assertTrue(strictlyEqual.execute(bigInteger, bigIntegerCopy).asBoolean());
                // Of course, when explicitly converted to JS BigInt, JS value semantics apply.
                assertTrue(strictlyEqual.execute(toBigInt.execute(bigInteger), toBigInt.execute(bigIntegerCopy)).asBoolean());

                // Two equal BigIntegers are converted to the same numeric value+type, and hence ==.
                assertTrue(looselyEqual.execute(bigInteger, bigIntegerCopy).asBoolean());

                // (bigint) === (numeric) will be true iff the numeric value is a BigInt, too.
                assertEquals(message, isJSBigInt, strictlyEqual.execute(jsValue, bigIntegerAsJSBigInt).asBoolean());
                assertEquals(message, isJSBigInt, strictlyEqual.execute(bigIntegerAsJSBigInt, jsValue).asBoolean());

                // (bigint) == (numeric) of the same value; must always be true.
                assertTrue(message, looselyEqual.execute(jsValue, bigIntegerAsJSBigInt).asBoolean());
                assertTrue(message, looselyEqual.execute(bigIntegerAsJSBigInt, jsValue).asBoolean());

                if (bigIntegerAsValue.fitsInLong()) {
                    assertTrue(message, looselyEqual.execute(bigInteger, bigInteger.longValue()).asBoolean());
                    assertTrue(message, looselyEqual.execute(bigInteger.longValue(), bigInteger).asBoolean());

                    assertTrue(message, looselyEqual.execute(bigIntegerAsJSBigInt, bigInteger.longValue()).asBoolean());
                    assertTrue(message, looselyEqual.execute(bigInteger.longValue(), bigIntegerAsJSBigInt).asBoolean());

                    assertTrue(message, strictlyEqual.execute(bigInteger, bigInteger.longValue()).asBoolean());
                    assertTrue(message, strictlyEqual.execute(bigInteger.longValue(), bigInteger).asBoolean());

                    assertFalse(message, strictlyEqual.execute(bigIntegerAsJSBigInt, bigInteger.longValue()).asBoolean());
                    assertFalse(message, strictlyEqual.execute(bigInteger.longValue(), bigIntegerAsJSBigInt).asBoolean());
                }
                if (bigIntegerAsValue.fitsInDouble()) {
                    assertTrue(message, looselyEqual.execute(bigInteger, bigInteger.doubleValue()).asBoolean());
                    assertTrue(message, looselyEqual.execute(bigInteger.doubleValue(), bigInteger).asBoolean());

                    assertTrue(message, looselyEqual.execute(bigIntegerAsJSBigInt, bigInteger.doubleValue()).asBoolean());
                    assertTrue(message, looselyEqual.execute(bigInteger.doubleValue(), bigIntegerAsJSBigInt).asBoolean());

                    assertTrue(message, strictlyEqual.execute(bigInteger, bigInteger.doubleValue()).asBoolean());
                    assertTrue(message, strictlyEqual.execute(bigInteger.doubleValue(), bigInteger).asBoolean());

                    assertFalse(message, strictlyEqual.execute(bigIntegerAsJSBigInt, bigInteger.doubleValue()).asBoolean());
                    assertFalse(message, strictlyEqual.execute(bigInteger.doubleValue(), bigIntegerAsJSBigInt).asBoolean());
                }
            }
        }
    }

    private static List<BigInteger> bigIntegersForArithmetic() {
        return List.of(
                        BigInteger.valueOf(0),

                        BigInteger.valueOf(Integer.MAX_VALUE),
                        BigInteger.valueOf(Integer.MIN_VALUE),
                        BigInteger.valueOf(Integer.MAX_VALUE + 1L),
                        BigInteger.valueOf(Integer.MIN_VALUE - 1L),

                        BigInteger.valueOf(JSRuntime.MAX_SAFE_INTEGER_LONG),
                        BigInteger.valueOf(JSRuntime.MIN_SAFE_INTEGER_LONG),
                        BigInteger.valueOf(JSRuntime.MAX_SAFE_INTEGER_LONG + 1L),
                        BigInteger.valueOf(JSRuntime.MIN_SAFE_INTEGER_LONG - 1L),

                        BigInteger.valueOf(Long.MAX_VALUE),
                        BigInteger.valueOf(Long.MIN_VALUE),
                        BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.valueOf(1)),
                        BigInteger.valueOf(Long.MIN_VALUE).subtract(BigInteger.valueOf(1)),

                        BigInteger.valueOf(2).pow(1000),
                        BigInteger.valueOf(2).pow(1000).negate(),
                        BigInteger.valueOf(2).pow(1100),
                        BigInteger.valueOf(2).pow(1100).negate());
    }

    private static boolean treatForeignBigIntegerAsBigInt = false;

    @Test
    public void testBigIntegerUnaryPlusAndNumber() {
        try (Context context = JSTest.newContextBuilder().build()) {
            Value toBigInt = context.eval(JavaScriptLanguage.ID, "(function(value) { return BigInt(value); })");

            Value plus = context.eval(JavaScriptLanguage.ID, "(function(value) { return +(value); })");
            Value toNumber = context.eval(JavaScriptLanguage.ID, "Number");

            List<BigInteger> bigIntegers = bigIntegersForArithmetic();

            for (int i = 0; i < bigIntegers.size(); i++) {
                BigInteger aAsBigInteger = bigIntegers.get(i);
                double aAsDouble = aAsBigInteger.doubleValue();
                Value aAsJSBigInt = toBigInt.execute(aAsBigInteger);

                for (Value aAsValue : foreignReprOf(aAsBigInteger).map(context::asValue).toList()) {
                    assertTrue(aAsValue.fitsInBigInteger());
                    boolean aIsBigInt = isBigInt(aAsValue);
                    if (!aIsBigInt) {
                        Value result = plus.execute(aAsValue);
                        assertEquals(aAsDouble, result.asDouble(), 0);
                        assertTrue(result.toString(), result.fitsInBigInteger() ||
                                        !Double.isFinite(result.asDouble()) || JSRuntime.isNegativeZero(result.asDouble()));
                    } else {
                        // TypeError: Cannot convert a BigInt value to a number.
                        JSTest.assertThrows(() -> plus.execute(aAsValue), JSErrorType.TypeError);
                        JSTest.assertThrows(() -> plus.execute(aAsJSBigInt), JSErrorType.TypeError);
                    }

                    Value result = toNumber.execute(aAsValue);
                    assertTrue(result.fitsInDouble());
                    assertEquals(aAsDouble, result.asDouble(), 0);
                }
            }
        }
    }

    @Test
    public void testBigIntegerUnaryMinus() {
        try (Context context = JSTest.newContextBuilder().build()) {
            Value toBigInt = context.eval(JavaScriptLanguage.ID, "(function(value) { return BigInt(value); })");

            Value minus = context.eval(JavaScriptLanguage.ID, "(function(value) { return -(value); })");

            List<BigInteger> bigIntegers = bigIntegersForArithmetic();

            for (int i = 0; i < bigIntegers.size(); i++) {
                BigInteger aAsBigInteger = bigIntegers.get(i);
                Value aAsJSBigInt = toBigInt.execute(aAsBigInteger);

                for (Value aAsValue : foreignReprOf(aAsBigInteger).map(context::asValue).toList()) {
                    assertTrue(aAsValue.fitsInBigInteger());
                    boolean aIsBigInt = isBigInt(aAsValue);

                    if (!aIsBigInt) {
                        Value result = minus.execute(aAsValue);
                        assertEquals(minus.execute(aAsBigInteger.doubleValue()).asDouble(), result.asDouble(), 0);
                        assertTrue(result.toString(), result.fitsInBigInteger() ||
                                        !Double.isFinite(result.asDouble()) || JSRuntime.isNegativeZero(result.asDouble()));
                    } else {
                        Value result = minus.execute(aAsJSBigInt);
                        assertTrue(result.fitsInBigInteger());
                        BigInteger resultAsBigInteger = result.asBigInteger();

                        if (treatForeignBigIntegerAsBigInt) {
                            result = minus.execute(aAsValue);
                            assertTrue(result.fitsInBigInteger());
                            assertEquals(resultAsBigInteger, result.asBigInteger());
                        } else {
                            JSTest.assertThrows(() -> minus.execute(aAsValue), JSErrorType.TypeError);
                        }
                    }
                }
            }
        }
    }

    @Test
    public void testBigIntegerBinaryArithmetic() {
        try (Context context = JSTest.newContextBuilder().build()) {
            Value toBigInt = context.eval(JavaScriptLanguage.ID, "(function(value) { return BigInt(value); })");

            Value add = context.eval(JavaScriptLanguage.ID, "(function(a, b) { return a + b; })");
            Value sub = context.eval(JavaScriptLanguage.ID, "(function(a, b) { return a - b; })");
            Value mul = context.eval(JavaScriptLanguage.ID, "(function(a, b) { return a * b; })");
            Value div = context.eval(JavaScriptLanguage.ID, "(function(a, b) { return a / b; })");
            Value mod = context.eval(JavaScriptLanguage.ID, "(function(a, b) { return a % b; })");

            Value[] binaryOps = new Value[]{add, sub, mul, div, mod};

            List<BigInteger> bigIntegers = bigIntegersForArithmetic();

            for (Value binaryOp : binaryOps) {

                for (int i = 0; i < bigIntegers.size(); i++) {
                    BigInteger aAsBigInteger = bigIntegers.get(i);
                    Value aAsJSBigInt = toBigInt.execute(aAsBigInteger);

                    for (Value aAsValue : foreignReprOf(aAsBigInteger).map(context::asValue).toList()) {
                        boolean aIsBigInt = isBigInt(aAsValue);

                        for (int j = i; j < bigIntegers.size(); j++) {
                            BigInteger bAsBigInteger = j == i ? aAsBigInteger : bigIntegers.get(j);
                            Value bAsJSBigInt = toBigInt.execute(bAsBigInteger);

                            for (Value bAsValue : (j == i ? Stream.of(aAsValue) : foreignReprOf(bAsBigInteger).map(context::asValue)).toList()) {
                                assertTrue(aAsValue.fitsInBigInteger() && bAsValue.fitsInBigInteger());
                                boolean bIsBigInt = isBigInt(bAsValue);
                                boolean bothBigInt = aIsBigInt && bIsBigInt;

                                if (!aIsBigInt && !bIsBigInt) {
                                    Value result = binaryOp.execute(aAsValue, bAsValue);
                                    assertEquals(binaryOp.execute(aAsBigInteger.doubleValue(), bAsBigInteger.doubleValue()).asDouble(), result.asDouble(), 0);
                                    if (binaryOp != div && binaryOp != mod) {
                                        assertTrue(result.toString(), result.fitsInBigInteger() ||
                                                        !Double.isFinite(result.asDouble()) || JSRuntime.isNegativeZero(result.asDouble()));
                                    }
                                    // TypeError: Cannot mix BigInt and other types
                                    JSTest.assertThrows(() -> binaryOp.execute(aAsJSBigInt, bAsValue), JSErrorType.TypeError);
                                    JSTest.assertThrows(() -> binaryOp.execute(aAsValue, bAsJSBigInt), JSErrorType.TypeError);
                                } else if (bothBigInt) {
                                    Value result = binaryOp.execute(aAsJSBigInt, bAsJSBigInt);
                                    BigInteger resultAsBigInteger = result.asBigInteger();
                                    assertTrue(result.fitsInBigInteger());

                                    if (treatForeignBigIntegerAsBigInt) {
                                        result = binaryOp.execute(aAsValue, bAsValue);
                                        assertTrue(result.fitsInBigInteger());
                                        assertEquals(resultAsBigInteger, result.asBigInteger());

                                        result = binaryOp.execute(aAsJSBigInt, bAsValue);
                                        assertTrue(result.fitsInBigInteger());
                                        assertEquals(resultAsBigInteger, result.asBigInteger());

                                        result = binaryOp.execute(aAsValue, bAsJSBigInt);
                                        assertTrue(result.fitsInBigInteger());
                                        assertEquals(resultAsBigInteger, result.asBigInteger());
                                    } else {
                                        JSTest.assertThrows(() -> binaryOp.execute(aAsValue, bAsValue), JSErrorType.TypeError);
                                        JSTest.assertThrows(() -> binaryOp.execute(aAsJSBigInt, bAsValue), JSErrorType.TypeError);
                                        JSTest.assertThrows(() -> binaryOp.execute(aAsValue, bAsJSBigInt), JSErrorType.TypeError);
                                    }
                                } else {
                                    assert !bothBigInt;
                                    // TypeError: Cannot mix BigInt and other types
                                    // or not fitsInDouble and requires explicit cast to BigInt
                                    JSTest.assertThrows(() -> binaryOp.execute(aAsValue, bAsValue), JSErrorType.TypeError);
                                    if (aIsBigInt) {
                                        JSTest.assertThrows(() -> binaryOp.execute(aAsJSBigInt, bAsValue), JSErrorType.TypeError);
                                    }
                                    if (bIsBigInt) {
                                        JSTest.assertThrows(() -> binaryOp.execute(aAsValue, bAsJSBigInt), JSErrorType.TypeError);
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    public void testBigIntegerShift() {
        try (Context context = JSTest.newContextBuilder().build()) {
            Value toBigInt = context.eval(JavaScriptLanguage.ID, "(function(value) { return BigInt(value); })");

            Value shl = context.eval(JavaScriptLanguage.ID, "(function(a, b) { return a << b; })");
            Value sar = context.eval(JavaScriptLanguage.ID, "(function(a, b) { return a >> b; })");
            Value shr = context.eval(JavaScriptLanguage.ID, "(function(a, b) { return a >>> b; })");
            Value exp = context.eval(JavaScriptLanguage.ID, "(function(a, b) { return a ** b; })");

            Value[] binaryOps = new Value[]{shl, sar, shr, exp};

            List<BigInteger> bigIntegers = bigIntegersForArithmetic();
            List<BigInteger> rhsBigIntegers = List.of(
                            BigInteger.valueOf(0),
                            BigInteger.valueOf(16),
                            BigInteger.valueOf(64),
                            BigInteger.valueOf(-64),
                            BigInteger.valueOf(Integer.MAX_VALUE),
                            BigInteger.valueOf(Long.MAX_VALUE));

            for (Value binaryOp : binaryOps) {

                for (int i = 0; i < bigIntegers.size(); i++) {
                    BigInteger aAsBigInteger = bigIntegers.get(i);
                    Value aAsJSBigInt = toBigInt.execute(aAsBigInteger);

                    for (Value aAsValue : foreignReprOf(aAsBigInteger).map(context::asValue).toList()) {
                        boolean aIsBigInt = isBigInt(aAsValue);

                        for (int j = 0; j < rhsBigIntegers.size(); j++) {
                            BigInteger bAsBigInteger = rhsBigIntegers.get(j);
                            Value bAsJSBigInt = toBigInt.execute(bAsBigInteger);

                            for (Value bAsValue : Stream.concat(foreignReprOf(bAsBigInteger).map(context::asValue), Stream.of(bAsJSBigInt)).toList()) {
                                assertTrue(aAsValue.fitsInBigInteger() && bAsValue.fitsInBigInteger());
                                boolean bIsBigInt = isBigInt(bAsValue);
                                boolean bothBigInt = aIsBigInt && bIsBigInt;

                                if (!aIsBigInt && !bIsBigInt) {
                                    Value result = binaryOp.execute(aAsValue, bAsValue);
                                    assertEquals(binaryOp.execute(aAsBigInteger.doubleValue(), bAsBigInteger.doubleValue()).asDouble(), result.asDouble(), 0);

                                    // TypeError: Cannot mix BigInt and other types
                                    JSTest.assertThrows(() -> binaryOp.execute(aAsJSBigInt, bAsValue), JSErrorType.TypeError);
                                    JSTest.assertThrows(() -> binaryOp.execute(aAsValue, bAsJSBigInt), JSErrorType.TypeError);
                                } else if (bothBigInt) {
                                    Value result = null;
                                    BigInteger resultAsBigInteger = null;
                                    JSErrorType expectedError;
                                    if (binaryOp == shr) {
                                        // BigInts have no unsigned right shift.
                                        JSTest.assertThrows(() -> binaryOp.execute(aAsJSBigInt, bAsJSBigInt), JSErrorType.TypeError);
                                        expectedError = JSErrorType.TypeError;
                                    } else {
                                        try {
                                            result = binaryOp.execute(aAsJSBigInt, bAsJSBigInt);
                                            resultAsBigInteger = result.asBigInteger();
                                            assertTrue(result.fitsInBigInteger());
                                            expectedError = null;
                                        } catch (PolyglotException ex) {
                                            // Result too big, or negative exponent
                                            if (Objects.requireNonNull(ex.getMessage()).startsWith("RangeError")) {
                                                expectedError = JSErrorType.RangeError;
                                            } else {
                                                throw ex;
                                            }
                                        }
                                    }

                                    if (expectedError == null) {
                                        result = binaryOp.execute(aAsValue, bAsValue);
                                        assertTrue(result.fitsInBigInteger());
                                        assertEquals(resultAsBigInteger, result.asBigInteger());

                                        result = binaryOp.execute(aAsJSBigInt, bAsValue);
                                        assertTrue(result.fitsInBigInteger());
                                        assertEquals(resultAsBigInteger, result.asBigInteger());

                                        result = binaryOp.execute(aAsValue, bAsJSBigInt);
                                        assertTrue(result.fitsInBigInteger());
                                        assertEquals(resultAsBigInteger, result.asBigInteger());
                                    } else {
                                        JSTest.assertThrows(() -> binaryOp.execute(aAsValue, bAsValue), expectedError);
                                        JSTest.assertThrows(() -> binaryOp.execute(aAsJSBigInt, bAsValue), expectedError);
                                        JSTest.assertThrows(() -> binaryOp.execute(aAsValue, bAsJSBigInt), expectedError);
                                    }
                                } else {
                                    assert !bothBigInt;
                                    // TypeError: Cannot mix BigInt and other types
                                    // or not fitsInDouble and requires explicit cast to BigInt
                                    JSTest.assertThrows(() -> binaryOp.execute(aAsValue, bAsValue), JSErrorType.TypeError);
                                    if (aIsBigInt) {
                                        JSTest.assertThrows(() -> binaryOp.execute(aAsJSBigInt, bAsValue), JSErrorType.TypeError);
                                    }
                                    if (bIsBigInt) {
                                        JSTest.assertThrows(() -> binaryOp.execute(aAsValue, bAsJSBigInt), JSErrorType.TypeError);
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    public void testJSONStringify() {
        try (Context context = JSTest.newContextBuilder().build()) {
            Value toBigInt = context.eval(JavaScriptLanguage.ID, "(function(value) { return BigInt(value); })");

            Value stringify1 = context.eval(JavaScriptLanguage.ID, "(function(value) { return JSON.stringify(value); })");
            Value stringify2 = context.eval(JavaScriptLanguage.ID, "(function(value) { return JSON.stringify({key: value}); })");

            List<BigInteger> bigIntegers = bigIntegersForArithmetic();

            for (int i = 0; i < bigIntegers.size(); i++) {
                BigInteger aAsBigInteger = bigIntegers.get(i);

                for (Value aAsValue : foreignReprOf(aAsBigInteger).map(context::asValue).toList()) {
                    assertTrue(aAsValue.fitsInBigInteger());
                    Value aAsJSBigInt = toBigInt.execute(aAsBigInteger);

                    if (aAsValue.fitsInDouble() && !isBigInt(aAsValue)) {
                        double aAsDouble = aAsBigInteger.doubleValue();
                        String expectedString = JSRuntime.doubleToString(aAsDouble).toJavaStringUncached();
                        Value result = stringify1.execute(aAsDouble);
                        assertEquals(expectedString, result.asString());
                        result = stringify1.execute(aAsValue);
                        assertEquals(expectedString, result.asString());

                        expectedString = "{\"key\":" + expectedString + "}";
                        result = stringify2.execute(aAsDouble);
                        assertEquals(expectedString, result.asString());
                        result = stringify2.execute(aAsValue);
                        assertEquals(expectedString, result.asString());
                    } else {
                        assert aAsValue.fitsInBigInteger();
                        // TypeError: Do not know how to serialize a BigInt.
                        JSTest.assertThrows(() -> stringify1.execute(aAsValue), JSErrorType.TypeError);
                        JSTest.assertThrows(() -> stringify2.execute(aAsValue), JSErrorType.TypeError);
                        JSTest.assertThrows(() -> stringify1.execute(aAsJSBigInt), JSErrorType.TypeError);
                        JSTest.assertThrows(() -> stringify2.execute(aAsJSBigInt), JSErrorType.TypeError);
                    }
                }
            }
        }
    }

    @Test
    public void testCollectionsNormalizeKey() {
        try (Context context = JSTest.newContextBuilder().build()) {
            Value setAdd1stHas2nd = context.eval(JavaScriptLanguage.ID, "(function(a, b) { var s = new Set(); s.add(a); return s.has(b); })");
            Value setAddBothSize = context.eval(JavaScriptLanguage.ID, "(function(a, b) { var s = new Set(); s.add(a); s.add(b); return s.size; })");

            List<BigInteger> bigIntegers = bigIntegersForArithmetic();

            for (int i = 0; i < bigIntegers.size(); i++) {
                BigInteger aAsBigInteger = bigIntegers.get(i);

                for (Value aAsValue : Stream.concat(foreignReprOf(aAsBigInteger), jsReprOf(aAsBigInteger)).map(context::asValue).toList()) {
                    boolean aIsBigInt = isJSBigInt(aAsValue) || !aAsValue.fitsInDouble();

                    for (Value bAsValue : Stream.concat(foreignReprOf(aAsBigInteger), jsReprOf(aAsBigInteger)).map(context::asValue).toList()) {
                        assertTrue(aAsValue.fitsInBigInteger() && bAsValue.fitsInBigInteger());
                        boolean bIsBigInt = isJSBigInt(bAsValue) || !bAsValue.fitsInDouble();

                        String msg = aAsValue + " (" + (aIsBigInt ? "bigint" : "number") + "), " + bAsValue + " (" + (bIsBigInt ? "bigint" : "number") + ")";
                        if (aIsBigInt == bIsBigInt) {
                            assertTrue(msg, setAdd1stHas2nd.execute(aAsValue, bAsValue).asBoolean());
                            assertEquals(msg, 1, setAddBothSize.execute(aAsValue, bAsValue).asInt());
                        } else {
                            assertFalse(msg, setAdd1stHas2nd.execute(aAsValue, bAsValue).asBoolean());
                            assertEquals(msg, 2, setAddBothSize.execute(aAsValue, bAsValue).asInt());
                        }
                    }
                }
            }
        }
    }

    private static boolean isBigInt(Value value) {
        return (treatForeignBigIntegerAsBigInt && !value.fitsInDouble()) || isJSBigInt(value);
    }

    private static boolean isJSBigInt(Value value) {
        if (value.fitsInBigInteger() &&
                        (value.getMetaObject() != null && "bigint".equals(value.getMetaObject().getMetaSimpleName()))) {
            return true;
        }
        return false;
    }

    private static Stream<Object> foreignReprOf(BigInteger bigInteger) {
        if (BigInt.fromBigInteger(bigInteger).fitsInLong()) {
            return Stream.of(bigInteger, new ForeignBigInteger(bigInteger), bigInteger.longValueExact());
        } else {
            return Stream.of(bigInteger, new ForeignBigInteger(bigInteger));
        }
    }

    private static Stream<Object> jsReprOf(BigInteger bigInteger) {
        BigInt jsBigInt = BigInt.fromBigInteger(bigInteger);
        if (jsBigInt.fitsInDouble()) {
            return Stream.of(jsBigInt, jsBigInt.doubleValue());
        } else {
            return Stream.of(jsBigInt);
        }
    }
}

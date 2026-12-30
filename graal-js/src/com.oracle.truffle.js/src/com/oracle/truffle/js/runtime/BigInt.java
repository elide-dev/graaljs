/*
 * Copyright (c) 2018, 2026, Oracle and/or its affiliates. All rights reserved.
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
package com.oracle.truffle.js.runtime;

import java.math.BigDecimal;
import java.math.BigInteger;

import org.jspecify.annotations.Nullable;

import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.CompilerDirectives.ValueType;
import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.interop.TruffleObject;
import com.oracle.truffle.api.interop.UnsupportedMessageException;
import com.oracle.truffle.api.library.ExportLibrary;
import com.oracle.truffle.api.library.ExportMessage;
import com.oracle.truffle.api.profiles.ConditionProfile;
import com.oracle.truffle.api.strings.TruffleString;
import com.oracle.truffle.js.lang.JavaScriptLanguage;
import com.oracle.truffle.js.runtime.interop.JSMetaType;

@ExportLibrary(InteropLibrary.class)
@ValueType
public final class BigInt implements Comparable<BigInt>, TruffleObject {

    // A compact value is the signed low word plus extension * 2^64. Zero extension
    // keeps the signed-long fast path. Seven more value bits fit in one byte even
    // after correcting for the sign of the low word. Larger values use wide.
    private static final byte WIDE = Byte.MIN_VALUE;
    private static final int HIGH_BITS = 7;
    private static final int HIGH_LIMIT = 1 << (HIGH_BITS - 1);
    private final byte extension;
    private final long compact;
    private final @Nullable BigInteger wide;
    private final boolean foreign;

    public static final BigInt ZERO = new BigInt(BigInteger.ZERO);
    public static final BigInt ONE = new BigInt(BigInteger.ONE);
    public static final BigInt TWO = new BigInt(BigInteger.valueOf(2));
    public static final BigInt NEGATIVE_ONE = new BigInt(BigInteger.valueOf(-1));

    public static final BigInt MAX_INT = new BigInt(BigInteger.valueOf(Integer.MAX_VALUE));
    public static final BigInt MIN_INT = new BigInt(BigInteger.valueOf(Integer.MIN_VALUE));

    private static final int CACHE_LIMIT = 512;
    private static final BigInteger[] SMALL_VALUES = new BigInteger[2 * CACHE_LIMIT];
    private static final BigInt[] SMALL = new BigInt[2 * CACHE_LIMIT];

    static {
        for (int i = -CACHE_LIMIT; i < CACHE_LIMIT; i++) {
            SMALL_VALUES[i + CACHE_LIMIT] = BigInteger.valueOf(i);
            SMALL[i + CACHE_LIMIT] = switch (i) {
                case -1 -> NEGATIVE_ONE;
                case 0 -> ZERO;
                case 1 -> ONE;
                case 2 -> TWO;
                default -> new BigInt(i);
            };
        }
    }

    public BigInt(BigInteger v) {
        this(v, false);
    }

    private BigInt(BigInteger v, boolean foreign) {
        this.foreign = foreign;
        compact = v.longValue();
        int bits = v.bitLength();
        if (bits < Long.SIZE) {
            extension = 0;
            wide = null;
        } else {
            // Keep the existing magnitude for conversions and the general arithmetic path.
            wide = v;
            if (bits == Long.SIZE) {
                extension = (byte) v.signum();
            } else if (bits < Long.SIZE + HIGH_BITS) {
                extension = (byte) (v.shiftRight(Long.SIZE).intValue() - (compact >> 63));
            } else {
                extension = WIDE;
            }
        }
    }

    private BigInt(long v) {
        this(v, (byte) 0, null);
    }

    private BigInt(long compact, byte extension, @Nullable BigInteger wide) {
        this.extension = extension;
        this.foreign = false;
        this.compact = compact;
        this.wide = wide;
    }

    private long highWord() {
        return extension + (compact >> 63);
    }

    private static boolean fitsHighWord(long high) {
        return high >= -HIGH_LIMIT && high < HIGH_LIMIT;
    }

    private static BigInt fromWords(long high, long low) {
        assert fitsHighWord(high);
        // Keep a single allocation site in compiled code for scalar replacement.
        long correction = high - (low >> 63);
        if (CompilerDirectives.inInterpreter() && correction == 0) {
            return valueOf(low);
        }
        return new BigInt(low, (byte) correction, null);
    }

    @TruffleBoundary
    public static BigInt fromBigInteger(BigInteger value) {
        if (value.equals(BigInteger.ZERO)) {
            return ZERO;
        } else if (value.equals(BigInteger.ONE)) {
            return ONE;
        } else {
            return new BigInt(value);
        }
    }

    @TruffleBoundary
    public static BigInt fromForeignBigInteger(BigInteger value) {
        return new BigInt(value, true);
    }

    @TruffleBoundary
    public static BigInt valueOf(String s) {
        return new BigInt(parseBigInteger(s));
    }

    public static BigInt valueOf(long i) {
        if (i >= -CACHE_LIMIT && i < CACHE_LIMIT) {
            return SMALL[(int) i + CACHE_LIMIT];
        }
        return new BigInt(i);
    }

    @TruffleBoundary
    public static BigInt valueOfUnsigned(long i) {
        if (i >= 0) {
            return new BigInt(i);
        } else {
            return new BigInt(i, (byte) 1, null);
        }
    }

    @TruffleBoundary
    private static BigInteger parseBigInteger(String valueString) {
        String trimmedString = JSRuntime.trimJSWhiteSpace(valueString);

        if (trimmedString.isEmpty()) {
            return BigInteger.ZERO;
        }

        int firstDigitIndex = 0;
        int radix = 10;
        char firstChar = trimmedString.charAt(0);
        if (firstChar == '+' || firstChar == '-') {
            firstDigitIndex = 1;
        } else if (firstChar == '0' && trimmedString.length() > 2) {
            radix = switch (trimmedString.charAt(1)) {
                case 'x', 'X' -> 16;
                case 'o', 'O' -> 8;
                case 'b', 'B' -> 2;
                default -> 10;
            };
            if (radix != 10) {
                firstDigitIndex = 2;
            }
        }

        validateAsciiDigits(trimmedString, firstDigitIndex, radix);
        String digits = radix == 10 ? trimmedString : trimmedString.substring(firstDigitIndex);
        return new BigInteger(digits, radix);
    }

    private static void validateAsciiDigits(String string, int firstDigitIndex, int radix) {
        if (firstDigitIndex >= string.length()) {
            throw new NumberFormatException();
        }
        for (int i = firstDigitIndex; i < string.length(); i++) {
            if (JSRuntime.valueInRadix(string.charAt(i), radix) == -1) {
                throw new NumberFormatException();
            }
        }
    }

    @TruffleBoundary
    public int intValue() {
        return (int) compact;
    }

    @TruffleBoundary
    public double doubleValue() {
        return extension == 0 ? compact : bigIntegerValue().doubleValue();
    }

    @TruffleBoundary
    public static double doubleValueOf(BigInteger value) {
        return value.doubleValue();
    }

    @TruffleBoundary
    public BigInteger bigIntegerValue() {
        if (wide != null) {
            return wide;
        }
        if (extension != 0) {
            // Materialize a single magnitude when leaving the compact arithmetic path.
            byte[] bytes = new byte[1 + Long.BYTES];
            bytes[0] = (byte) highWord();
            for (int i = 0; i < Long.BYTES; i++) {
                bytes[Long.BYTES - i] = (byte) (compact >>> (i * Byte.SIZE));
            }
            return new BigInteger(bytes);
        }
        return compact >= -CACHE_LIMIT && compact < CACHE_LIMIT ? SMALL_VALUES[(int) compact + CACHE_LIMIT] : BigInteger.valueOf(compact);
    }

    @TruffleBoundary
    public BigInt toBigInt64() {
        return valueOf(compact);
    }

    @TruffleBoundary
    public BigInt toBigUint64() {
        return valueOfUnsigned(compact);
    }

    @TruffleBoundary
    public BigInt pow(int e) {
        return new BigInt(bigIntegerValue().pow(e));
    }

    @TruffleBoundary
    public BigInt mod(BigInt m) {
        return new BigInt(bigIntegerValue().mod(m.bigIntegerValue()));
    }

    @Override
    public int compareTo(BigInt b) {
        if (extension != WIDE && b.extension != WIDE) {
            return extension == b.extension ? Long.compare(compact, b.compact) : Integer.compare(extension, b.extension);
        }
        return compareWide(b);
    }

    @TruffleBoundary
    private int compareWide(BigInt b) {
        return bigIntegerValue().compareTo(b.bigIntegerValue());
    }

    @TruffleBoundary
    public int compareValueTo(long b) {
        return extension == 0 ? Long.compare(compact, b) : signum();
    }

    @TruffleBoundary
    public int compareValueTo(double b) {

        assert !Double.isNaN(b) : "unexpected NAN in BigInt bigIntegerValue() comparison";

        if (b == Double.POSITIVE_INFINITY) {
            return -1;
        } else if (b == Double.NEGATIVE_INFINITY) {
            return 1;
        } else {
            if (bitLength() > 1024) {
                // value uses more bits than can fit into double
                return signum();
            } else {
                BigDecimal thisValue = new BigDecimal(bigIntegerValue());
                BigDecimal theOtherValue = new BigDecimal(b);
                return thisValue.compareTo(theOtherValue);
            }
        }
    }

    public BigInt subtract(BigInt b) {
        if (extension == 0 && b.extension == 0) {
            long difference = compact - b.compact;
            if (((compact ^ b.compact) & (compact ^ difference)) >= 0) {
                return valueOf(difference);
            }
        }
        return subtractWide(b);
    }

    @TruffleBoundary
    private BigInt subtractWide(BigInt b) {
        return new BigInt(bigIntegerValue().subtract(b.bigIntegerValue()));
    }

    public BigInt add(BigInt b) {
        if (extension != WIDE && b.extension != WIDE) {
            long sum = compact + b.compact;
            if (extension == 0 && b.extension == 0 && ((compact ^ sum) & (b.compact ^ sum)) >= 0) {
                return valueOf(sum);
            }
            long high = highWord() + b.highWord() + (Long.compareUnsigned(sum, compact) < 0 ? 1 : 0);
            if (fitsHighWord(high)) {
                return fromWords(high, sum);
            }
        }
        return addWide(b);
    }

    @TruffleBoundary
    private BigInt addWide(BigInt b) {
        return new BigInt(bigIntegerValue().add(b.bigIntegerValue()));
    }

    @TruffleBoundary
    public String toString(int radix) {
        return bigIntegerValue().toString(radix);
    }

    @TruffleBoundary
    public TruffleString toTString() {
        return toTString(10);
    }

    @TruffleBoundary
    public TruffleString toTString(int radix) {
        return Strings.fromJavaString(bigIntegerValue().toString(radix));
    }

    @TruffleBoundary
    public boolean testBit(int n) {
        return bigIntegerValue().testBit(n);
    }

    @TruffleBoundary(allowInlining = true)
    public int signum() {
        if (extension == 0) {
            return Long.signum(compact);
        }
        if (extension == WIDE) {
            assert wide != null;
            return wide.signum();
        }
        return Integer.signum(extension);
    }

    @TruffleBoundary
    public BigInt negate() {
        if (bitLength() < 63) {
            return valueOf(-compact);
        }
        return new BigInt(bigIntegerValue().negate());
    }

    @TruffleBoundary
    public BigInt not() {
        return new BigInt(bigIntegerValue().not());
    }

    @Override
    @TruffleBoundary
    public int hashCode() {
        return 31 + (extension == 0 ? Long.hashCode(compact) : bigIntegerValue().hashCode());
    }

    @Override
    @TruffleBoundary
    public boolean equals(Object obj) {
        if (!(obj instanceof BigInt other) || compact != other.compact || extension != other.extension) {
            return false;
        }
        if (extension == WIDE) {
            assert wide != null;
            return wide.equals(other.wide);
        }
        return true;
    }

    @TruffleBoundary
    public BigInt and(BigInt b) {
        return new BigInt(bigIntegerValue().and(b.bigIntegerValue()));
    }

    @TruffleBoundary
    public BigInt or(BigInt b) {
        return new BigInt(bigIntegerValue().or(b.bigIntegerValue()));
    }

    @TruffleBoundary
    public BigInt xor(BigInt b) {
        return new BigInt(bigIntegerValue().xor(b.bigIntegerValue()));
    }

    private boolean fitsProduct(BigInt b) {
        // The product of two signed longs or a 71-bit value and a signed int
        // fits in two words, including the correction for each low word's sign.
        return (extension == 0 && b.extension == 0) ||
                        (extension != WIDE && b.extension == 0 && b.compact == (int) b.compact) ||
                        (b.extension != WIDE && extension == 0 && compact == (int) compact);
    }

    private long productHigh(BigInt b) {
        assert fitsProduct(b);
        return Math.multiplyHigh(compact, b.compact) + extension * b.compact + b.extension * compact;
    }

    public BigInt multiplyAdd(BigInt factor, BigInt offset) {
        return multiplyAdd(factor, offset, ConditionProfile.getUncached());
    }

    public BigInt multiplyAdd(BigInt factor, BigInt offset, ConditionProfile cachedResult) {
        if (fitsProduct(factor) && offset.extension != WIDE) {
            // Even with a 71-bit offset the exact sum fits in two signed words.
            long product = compact * factor.compact;
            long low = product + offset.compact;
            long high = productHigh(factor) + offset.highWord() + (Long.compareUnsigned(low, product) < 0 ? 1 : 0);
            // Profile this choice at the arithmetic site so a wide-only site can still
            // scalar-replace its intermediate without merging with a cached reference.
            if (cachedResult.profile(high == (low >> 63) && low >= -CACHE_LIMIT && low < CACHE_LIMIT)) {
                return SMALL[(int) low + CACHE_LIMIT];
            }
            if (fitsHighWord(high)) {
                return fromWords(high, low);
            }
        }
        return multiplyAddWide(factor, offset);
    }

    @TruffleBoundary
    private BigInt multiplyAddWide(BigInt factor, BigInt offset) {
        try {
            return new BigInt(bigIntegerValue().multiply(factor.bigIntegerValue()).add(offset.bigIntegerValue()));
        } catch (ArithmeticException e) {
            throw Errors.createRangeErrorBigIntMaxSizeExceeded();
        }
    }

    public BigInt multiply(BigInt b) {
        if (fitsProduct(b)) {
            long product = compact * b.compact;
            long high = productHigh(b);
            if (high == (product >> 63)) {
                return valueOf(product);
            }
            if (fitsHighWord(high)) {
                return fromWords(high, product);
            }
        }
        return multiplyWide(b);
    }

    @TruffleBoundary
    private BigInt multiplyWide(BigInt b) {
        return new BigInt(bigIntegerValue().multiply(b.bigIntegerValue()));
    }

    @TruffleBoundary
    public BigInt divide(BigInt b) {
        return new BigInt(bigIntegerValue().divide(b.bigIntegerValue()));
    }

    @TruffleBoundary
    public BigInt remainder(BigInt b) {
        return new BigInt(bigIntegerValue().remainder(b.bigIntegerValue()));
    }

    @TruffleBoundary
    public BigInt[] divideAndRemainder(BigInt b) {
        BigInteger[] qr = bigIntegerValue().divideAndRemainder(b.bigIntegerValue());
        return new BigInt[]{new BigInt(qr[0]), new BigInt(qr[1])};
    }

    @TruffleBoundary
    public BigInt shiftLeft(int b) {
        return new BigInt(bigIntegerValue().shiftLeft(b));
    }

    /** A nonnegative shift count can saturate without converting it to a negative BigInt. */
    public BigInt shiftRightNonNegative(BigInt count) {
        assert count.signum() >= 0;
        if (count.extension != 0 || count.compact > Integer.MAX_VALUE) {
            return signum() < 0 ? NEGATIVE_ONE : ZERO;
        }
        int shift = (int) count.compact;
        return shiftRight(shift);
    }

    public BigInt shiftRight(int b) {
        if (b >= 0 && extension != WIDE) {
            if (extension == 0) {
                return valueOf(compact >> Math.min(63, b));
            }
            long high = highWord();
            if (b >= Long.SIZE) {
                return valueOf(high >> Math.min(63, b - Long.SIZE));
            }
            if (b == 0) {
                return clearForeign();
            }
            return fromWords(high >> b, (compact >>> b) | (high << (Long.SIZE - b)));
        }
        return shiftRightWide(b);
    }

    @TruffleBoundary
    private BigInt shiftRightWide(int b) {
        return new BigInt(bigIntegerValue().shiftRight(b));
    }

    @TruffleBoundary
    public BigInt abs() {
        return new BigInt(bigIntegerValue().abs());
    }

    @TruffleBoundary
    public long longValueExact() {
        return extension == 0 ? compact : bigIntegerValue().longValueExact();
    }

    @TruffleBoundary
    public long longValue() {
        return compact;
    }

    @Override
    @TruffleBoundary
    public String toString() {
        return bigIntegerValue().toString(10);
    }

    @SuppressWarnings("static-method")
    @ExportMessage
    boolean isNumber() {
        return true;
    }

    @SuppressWarnings("static-method")
    @ExportMessage
    boolean fitsInBigInteger() {
        return true;
    }

    @ExportMessage
    @TruffleBoundary
    boolean fitsInByte() {
        return bitLength() < Byte.SIZE;
    }

    @ExportMessage
    @TruffleBoundary
    boolean fitsInShort() {
        return bitLength() < Short.SIZE;
    }

    @ExportMessage
    @TruffleBoundary
    boolean fitsInInt() {
        return bitLength() < Integer.SIZE;
    }

    @ExportMessage
    @TruffleBoundary
    public boolean fitsInLong() {
        return extension == 0;
    }

    @ExportMessage
    @TruffleBoundary
    public boolean fitsInDouble() {
        if (bitLength() <= 53) { // 53 = size of double mantissa + 1
            return true;
        } else {
            double doubleValue = doubleValue();
            if (!Double.isFinite(doubleValue)) {
                return false;
            }
            return new BigDecimal(doubleValue).toBigIntegerExact().equals(bigIntegerValue());
        }
    }

    @ExportMessage
    @TruffleBoundary
    boolean fitsInFloat() {
        if (bitLength() <= 24) { // 24 = size of float mantissa + 1
            return true;
        } else {
            float floatValue = bigIntegerValue().floatValue();
            if (!Float.isFinite(floatValue)) {
                return false;
            }
            return new BigDecimal(floatValue).toBigIntegerExact().equals(bigIntegerValue());
        }
    }

    @ExportMessage
    BigInteger asBigInteger() {
        return bigIntegerValue();
    }

    @ExportMessage
    @TruffleBoundary
    byte asByte() throws UnsupportedMessageException {
        try {
            return bigIntegerValue().byteValueExact();
        } catch (ArithmeticException e) {
            throw UnsupportedMessageException.create();
        }
    }

    @ExportMessage
    @TruffleBoundary
    short asShort() throws UnsupportedMessageException {
        try {
            return bigIntegerValue().shortValueExact();
        } catch (ArithmeticException e) {
            throw UnsupportedMessageException.create();
        }
    }

    @ExportMessage
    @TruffleBoundary
    int asInt() throws UnsupportedMessageException {
        try {
            return bigIntegerValue().intValueExact();
        } catch (ArithmeticException e) {
            throw UnsupportedMessageException.create();
        }
    }

    @ExportMessage
    @TruffleBoundary
    long asLong() throws UnsupportedMessageException {
        try {
            return longValueExact();
        } catch (ArithmeticException e) {
            throw UnsupportedMessageException.create();
        }
    }

    @ExportMessage
    @TruffleBoundary
    float asFloat() throws UnsupportedMessageException {
        if (fitsInFloat()) {
            return extension == 0 ? compact : bigIntegerValue().floatValue();
        } else {
            throw UnsupportedMessageException.create();
        }
    }

    @ExportMessage
    @TruffleBoundary
    double asDouble() throws UnsupportedMessageException {
        if (fitsInDouble()) {
            return extension == 0 ? compact : bigIntegerValue().doubleValue();
        } else {
            throw UnsupportedMessageException.create();
        }
    }

    @SuppressWarnings("static-method")
    @ExportMessage
    boolean hasLanguageId() {
        return true;
    }

    @SuppressWarnings("static-method")
    @ExportMessage
    String getLanguageId() {
        return JavaScriptLanguage.ID;
    }

    @TruffleBoundary
    @ExportMessage
    Object toDisplayString(@SuppressWarnings("unused") boolean allowSideEffects) {
        return toString() + 'n';
    }

    @SuppressWarnings("static-method")
    @ExportMessage
    boolean hasMetaObject() {
        return true;
    }

    @SuppressWarnings("static-method")
    @ExportMessage
    Object getMetaObject() {
        return JSMetaType.JS_BIGINT;
    }

    public boolean isForeign() {
        return foreign;
    }

    public BigInt clearForeign() {
        if (!foreign) {
            return this;
        }
        // Preserve the representation chosen at the interop boundary. Reclassifying the
        // magnitude would bring BigInteger.bitLength() into Truffle runtime compilation.
        return extension == 0 ? valueOf(compact) : new BigInt(compact, extension, wide);
    }

    @TruffleBoundary(allowInlining = true)
    public int bitLength() {
        if (extension == 0) {
            return Long.SIZE - Long.numberOfLeadingZeros(compact < 0 ? ~compact : compact);
        }
        if (extension == WIDE) {
            assert wide != null;
            return wide.bitLength();
        }
        long high = highWord();
        return 2 * Long.SIZE - Long.numberOfLeadingZeros(high < 0 ? ~high : high);
    }
}

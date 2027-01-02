/*
 * Copyright (c) 2026, 2026, Oracle and/or its affiliates. All rights reserved.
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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicLong;

import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.GuestClock;
import org.graalvm.polyglot.Value;
import org.junit.Test;

import com.oracle.truffle.js.runtime.JSRealm;

public class JSClockTest {
    private static final class Clock implements GuestClock {
        private long epoch;
        private long ticks;

        Clock(long epoch, long ticks) {
            this.epoch = epoch;
            this.ticks = ticks;
        }

        @Override
        public long epochNanos() {
            return epoch;
        }

        @Override
        public long monotonicNanos() {
            return ticks;
        }

        @Override
        public void sleepNanos(long nanos) {
            epoch += nanos;
            ticks += nanos;
        }
    }

    private static Context.Builder builder(Engine engine) {
        return Context.newBuilder("js").option("js.performance", "true").engine(engine).timeZone(ZoneOffset.UTC).allowExperimentalOptions(true).option("js.temporal", "true");
    }

    private static Value probe(Context context) {
        return context.eval("js", """
                        const now = Date.now;
                        const fmt = new Intl.DateTimeFormat('en-US', {timeZone:'UTC', timeStyle:'medium'});
                        (ms, elapsed, origin) => {
                          for (let i = 0; i < 10; i++) {
                            if (now() !== ms || +new Date() !== ms || Date() !== new Date(ms).toString() ||
                                fmt.format() !== fmt.format(ms) || Temporal.Now.instant().epochMilliseconds !== ms ||
                                performance.now() !== elapsed || performance.timeOrigin !== origin ||
                                +new Date(123) !== 123 || new Date().getTimezoneOffset() !== 0) return false;
                          }
                          return true;
                        }
                        """);
    }

    /**
     * Native Image entry point. Require restoration so a fresh realm cannot mask a patch failure.
     */
    public static void main(String[] args) {
        Clock clock = new Clock(10000000000L, 7000000000L);
        Context.Builder config = Context.newBuilder("js").allowExperimentalOptions(true).timeZone(ZoneOffset.UTC);
        config.option("js.temporal", "true").option("js.performance", "true").option("engine.RequirePreinitializedContext", "true");
        AtomicLong seeds = new AtomicLong(42);
        try (Context restored = config.guestClock(clock).randomSeedSupplier(seeds::getAndIncrement).build()) {
            restored.initialize("js");
            assertEquals(43, seeds.get());
            assertEquals(new SplittableRandom(42).nextDouble(), restored.eval("js", "Math.random()").asDouble(), 0);
            Value sample = probe(restored);
            assertTrue(sample.execute(10000, 0, 10000).asBoolean());
            clock.epoch += 2000000000L;
            clock.ticks += 2000000000L;
            assertTrue(sample.execute(12000, 2000, 10000).asBoolean());
        }
        new JSClockTest().isolatedTime();
    }

    @Test
    public void isolatedTime() {
        Clock first = new Clock(10000000000L, 7000000000L);
        Clock second = new Clock(20000000000L, -1000000000L);
        try (Engine engine = Engine.newBuilder().allowExperimentalOptions(true).build();
                        Context a = builder(engine).guestClock(first).build();
                        Context b = builder(engine).guestClock(second).build();
                        Context system = builder(engine).build()) {
            Value sampleA = probe(a);
            Value sampleB = probe(b);
            assertTrue(sampleA.execute(10000, 0, 10000).asBoolean());
            assertTrue(sampleB.execute(20000, 0, 20000).asBoolean());
            first.epoch += 2000000000L;
            first.ticks += 2000000000L;
            assertTrue(sampleA.execute(12000, 2000, 10000).asBoolean());
            assertTrue(sampleB.execute(20000, 0, 20000).asBoolean());
            long before = System.currentTimeMillis();
            long now = system.eval("js", "Date.now()").asLong();
            assertTrue(now >= before && now <= System.currentTimeMillis());
        }
    }

    @Test
    public void failedBuildDoesNotLeakClock() {
        Clock clock = new Clock(0, 0);
        AtomicLong seeds = new AtomicLong();
        Context.Builder invalid = Context.newBuilder("js").option("js.unknown-option", "true");
        org.junit.Assert.assertThrows(IllegalArgumentException.class, () -> invalid.guestClock(clock).randomSeedSupplier(seeds::getAndIncrement).build());
        try (Context system = Context.create("js")) {
            assertTrue(system.eval("js", "Date.now()").asLong() > 0);
            assertEquals(0, seeds.get());
        }
    }

    @Test
    public void seededRandomPerRealm() {
        Clock clock = new Clock(0, 0);
        AtomicLong seeds = new AtomicLong(42);
        try (Engine engine = Engine.newBuilder().allowExperimentalOptions(true).build()) {
            Context.Builder config = builder(engine).option("js.v8-realm-builtin", "true");
            try (Context first = config.guestClock(clock).randomSeedSupplier(seeds::getAndIncrement).build();
                            Context replay = config.guestClock(clock).randomSeedSupplier(() -> 42).build();
                            Context unseeded = config.randomSeedSupplier(null).build()) {
                first.initialize("js");
                assertEquals(43, seeds.get());
                first.eval("js", "const child = Realm.create()");
                assertEquals(44, seeds.get());
                SplittableRandom parent = new SplittableRandom(42);
                SplittableRandom child = new SplittableRandom(43);
                for (int i = 0; i < 10; i++) {
                    double expected = parent.nextDouble();
                    assertEquals(expected, first.eval("js", "Math.random()").asDouble(), 0);
                    assertEquals(expected, replay.eval("js", "Math.random()").asDouble(), 0);
                    assertEquals(child.nextDouble(), first.eval("js", "Realm.eval(child, 'Math.random()')").asDouble(), 0);
                }
                assertTrue(unseeded.eval("js", "Math.random()").isNumber());
                assertEquals(44, seeds.get());
            }
        }
    }

    @Test
    public void seededStreamResumesFromOneWord() throws ReflectiveOperationException {
        Field generator = JSRealm.class.getDeclaredField("splittableRandom");
        Field state = JSRealm.class.getDeclaredField("seededRandomState");
        generator.setAccessible(true);
        state.setAccessible(true);
        Clock clock = new Clock(0, 0);
        try (Engine engine = Engine.newBuilder().allowExperimentalOptions(true).build()) {
            for (long seed : new long[]{0, -1, Long.MIN_VALUE, Long.MAX_VALUE}) {
                SplittableRandom expected = new SplittableRandom(seed);
                long checkpoint;
                try (Context context = builder(engine).guestClock(clock).randomSeedSupplier(() -> seed).build()) {
                    context.initialize("js");
                    context.enter();
                    try {
                        JSRealm realm = JSRealm.get(null);
                        Value random = context.eval("js", "Math.random");
                        for (int i = 0; i < 1024; i++) {
                            assertEquals(expected.nextDouble(), random.execute().asDouble(), 0);
                        }
                        assertNull(generator.get(realm));
                        checkpoint = state.getLong(realm);
                    } finally {
                        context.leave();
                    }
                }
                try (Context resumed = builder(engine).guestClock(clock).randomSeedSupplier(() -> checkpoint).build()) {
                    assertEquals(expected.nextDouble(), resumed.eval("js", "Math.random()").asDouble(), 0);
                }
            }
        }
    }

    @Test
    public void explicitGeneratorSharesTheGuestStream() {
        SplittableRandom expected = new SplittableRandom(42);
        try (Context context = Context.newBuilder("js").randomSeedSupplier(() -> 42).build()) {
            context.initialize("js");
            context.enter();
            try {
                JSRealm realm = JSRealm.get(null);
                assertEquals(expected.nextDouble(), context.eval("js", "Math.random()").asDouble(), 0);
                SplittableRandom generator = realm.getSplittableRandom();
                assertEquals(expected.nextDouble(), generator.nextDouble(), 0);
                assertEquals(expected.nextDouble(), context.eval("js", "Math.random()").asDouble(), 0);
                assertSame(generator, realm.getSplittableRandom());
            } finally {
                context.leave();
            }
        }
    }

    @Test
    public void workerWithoutEmbedderSources() {
        Context.Builder config = Context.newBuilder("js").allowCreateThread(true).allowExperimentalOptions(true).option("js.worker", "true");
        try (Context context = config.build()) {
            Value result = context.eval("js", """
                            new Worker("postMessage([Date.now(), Math.random()])", {type:'string'}).getMessage()
                            """);
            assertTrue(result.getArrayElement(0).asLong() > 0);
            double random = result.getArrayElement(1).asDouble();
            assertTrue(random >= 0 && random < 1);
        }
    }

    @Test
    public void seededWorker() {
        Clock clock = new Clock(0, 0);
        AtomicLong seeds = new AtomicLong();
        Context.Builder config = Context.newBuilder("js").allowCreateThread(true).allowExperimentalOptions(true).option("js.worker", "true");
        try (Context context = config.guestClock(clock).randomSeedSupplier(seeds::getAndIncrement).build()) {
            Value result = context.eval("js", "new Worker('postMessage(Math.random())', {type:'string'}).getMessage()");
            assertEquals(new SplittableRandom(1).nextDouble(), result.asDouble(), 0);
            assertEquals(new SplittableRandom(0).nextDouble(), context.eval("js", "Math.random()").asDouble(), 0);
            assertEquals(2, seeds.get());
        }
    }

    @Test
    public void workerClock() {
        Clock clock = new Clock(12000000000L, 1000000L);
        Context.Builder config = Context.newBuilder("js").allowCreateThread(true).allowExperimentalOptions(true).option("js.worker", "true").option("js.performance", "true");
        try (Context context = config.guestClock(clock).build()) {
            assertEquals("12000,12000,0", context.eval("js", """
                            new Worker("postMessage([Date.now(), performance.timeOrigin, performance.now()].join(','))",
                                       {type:'string'}).getMessage()
                            """).asString());
        }
    }

    @Test
    public void skippedLocalDay() {
        for (String zoneRules : new String[]{"false", "true"}) {
            Context.Builder config = Context.newBuilder("js").allowExperimentalOptions(true).option("js.zone-rules-based-time-zones", zoneRules).timeZone(ZoneId.of("Pacific/Apia"));
            try (Context context = config.guestClock(new Clock(0, 0)).build()) {
                // The date line moved from UTC-10 to UTC+14, skipping December 30 entirely.
                assertEquals("2011-12-30T22:00:00.000Z", context.eval("js", "new Date(2011, 11, 30, 12).toISOString()").asString());
                assertEquals(31, context.eval("js", "new Date('2011-12-30T12:00:00').getDate()").asInt());
            }
        }
    }

    @Test
    public void repeatedLocalHour() {
        for (String zoneRules : new String[]{"false", "true"}) {
            Context.Builder config = Context.newBuilder("js").allowExperimentalOptions(true).option("js.zone-rules-based-time-zones", zoneRules).timeZone(ZoneId.of("Europe/Moscow"));
            try (Context context = config.guestClock(new Clock(0, 0)).build()) {
                // Both instants read 01:30 locally. The constructor must choose the earlier one.
                assertEquals("2014-10-25T21:30:00.000Z", context.eval("js", "new Date(2014, 9, 26, 1, 30).toISOString()").asString());
                assertEquals(-240, context.eval("js", "new Date('2014-10-25T21:30:00Z').getTimezoneOffset()").asInt());
                assertEquals(-180, context.eval("js", "new Date('2014-10-25T22:30:00Z').getTimezoneOffset()").asInt());
            }
        }
    }

    @Test
    public void independentClockAndSeed() {
        Clock clock = new Clock(0, 0);
        AtomicLong seeds = new AtomicLong(42);
        Context.Builder config = Context.newBuilder("js").allowExperimentalOptions(true).option("js.test262-mode", "true");
        try (Context timed = config.guestClock(clock).build();
                        Context seeded = config.guestClock(null).randomSeedSupplier(seeds::getAndIncrement).build()) {
            assertEquals(0, timed.eval("js", "Date.now()").asLong());
            assertEquals(17, timed.eval("js", "$262.agent.sleep(17); Date.now()").asLong());
            assertEquals(42, seeds.get());
            assertTrue(seeded.eval("js", "Date.now()").asLong() > 0);
            assertEquals(new SplittableRandom(42).nextDouble(), seeded.eval("js", "Math.random()").asDouble(), 0);
            assertEquals(43, seeds.get());
        }
    }

    @Test
    public void independentResolution() {
        Clock clock = new Clock(-1, 999);
        try (Context context = Context.newBuilder("js").option("js.performance", "true").option("js.timer-resolution", "2000000").guestClock(clock).build()) {
            assertEquals(-2, context.eval("js", "Date.now()").asLong());
            clock.ticks += 3999999;
            assertEquals(2, context.eval("js", "performance.now()").asLong());
            assertEquals(-2, context.eval("js", "performance.timeOrigin").asLong());
            assertEquals(-2, context.eval("js", "Date.now()").asLong());
        }
    }
}

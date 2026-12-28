/*
 * Copyright (c) 2026 Elide Technologies, Inc.
 * SPDX-License-Identifier: UPL-1.0
 */

/**
 * @option temporal=true
 */

load('../assert.js');

// Alternate exact month-day/year-month checks with date and time prefix parses.
for (let i = 0; i < 3; i++) {
    assertThrows(() => Temporal.PlainTime.from("1231"), RangeError);
    assertSame("12:31:00", Temporal.PlainTime.from("T1231").toString());
    assertThrows(() => Temporal.PlainTime.from("200007"), RangeError);
    assertSame("20:00:07", Temporal.PlainTime.from("T200007").toString());
    assertSame("2024-02", Temporal.PlainYearMonth.from("2024-02[u-ca=iso8601]").toString());
    assertSame("02-29", Temporal.PlainMonthDay.from("--02-29[u-ca=iso8601]").toString());
    const date = Temporal.ZonedDateTime.from("2024-02-29T12:34:56.123+01:30[+01:30][u-ca=gregory]");
    assertSame("+01:30", date.offset);
    assertSame("gregory", date.calendarId);
    assertSame("UTC", Temporal.ZonedDateTime.from("2024-02-29T12:00Z[UTC]").timeZoneId);
    assertThrows(() => Temporal.PlainDate.from("2024-02-29[junk"), RangeError);
}

// Reuse a mix of dates, annotations and offsets as in Temporal and Intl tests.
(() => {
    const plain = Temporal.PlainDate.from("2024-02-29");
    let total = 0;
    for (let i = 0; i < 512; i++) {
        const date = plain.withCalendar(i % 2 ? "gregory" : "iso8601");
        const time = Temporal.PlainTime.from("T12:34:56.123456789");
        const zoned = Temporal.ZonedDateTime.from("2024-02-29T12:34:56+00:00[UTC][u-ca=iso8601]");
        total += date.toString().length + time.nanosecond + zoned.day;
    }
    if (total !== (818 + 10) * 512 + 14 * 256) throw Error("Temporal parse " + total);
    return total;
})

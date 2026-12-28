// Exercise the first named zone lookup separately from UTC and full enumeration.
(() => {
    const zone = new Temporal.ZonedDateTime(0n, "eUrOpE/pArIs");
    if (zone.timeZoneId !== "Europe/Paris" || zone.offset !== "+01:00") throw Error(zone);
    return zone.offsetNanoseconds;
})

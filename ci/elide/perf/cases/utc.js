// Measure cold with TZ=UTC, the default for this harness.
(() => {
    const id = Temporal.Now.timeZoneId();
    if (id !== "UTC") throw Error(id);
    return id.length;
})

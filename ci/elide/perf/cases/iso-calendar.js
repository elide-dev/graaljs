// Include the first calendar lookup in a fresh process.
(() => {
    const date = Temporal.PlainDate.from({year: 2024, month: 2, day: 29, calendar: "iSo8601"});
    if (date.calendarId !== "iso8601" || date.day !== 29) throw Error("calendar");
    return date.year;
})

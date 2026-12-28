// Node test/common checks Spanish date formatting at import. Measure this case cold.
(() => {
    const month = new Intl.DateTimeFormat("es", {month: "long"}).format(new Date(9e8));
    if (month !== "enero") throw Error(month);
    return month.length;
})

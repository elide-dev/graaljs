// Common unbound-method pattern in web platform tests and JavaScript harnesses.
(() => {
    const hasOwn = Object.prototype.hasOwnProperty;
    const receiver = {present: true};
    let count = 0;
    for (let i = 0; i < 65536; i++) {
        if (hasOwn.call(receiver, (i & 1) ? "present" : "missing")) count++;
    }
    if (count !== 32768) throw Error("hasOwnProperty.call");
    return count;
})

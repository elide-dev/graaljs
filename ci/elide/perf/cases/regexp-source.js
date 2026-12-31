// Generate distinct literals like Test262's BMP and Annex B source checks.
(() => {
    let checksum = 0;
    for (let i = 0x100; i < 0x900; i++) {
        const source = (i & 1 ? "\\" : "") + String.fromCharCode(i);
        const re = eval("/" + source + "/");
        if (re.source !== source || re.lastIndex !== 0) throw Error("source");
        checksum += re.source.length;
    }
    if (checksum !== 3072) throw Error("length");
    return checksum;
})

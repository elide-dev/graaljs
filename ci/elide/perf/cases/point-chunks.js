// Isolate the dense writes in Test262's Unicode range builder from string conversion.
(() => {
    const points = [];
    let checksum = 0;
    for (let start = 0; start <= 0x10ffff; start += 10000) {
        const end = Math.min(start + 10000, 0x110000);
        let length = 0;
        for (let point = start; point < end; point++) {
            points[length++] = point;
        }
        if (points.length !== end - start || points[0] !== start) throw Error("bad chunk");
        checksum += points[length - 1];
        points.length = 0;
    }
    if (checksum !== 111 * 112 * 5000 - 111 + 0x10ffff) throw Error("bad checksum");
    return checksum;
})

(() => {
    const out = [];
    for (let i = 0; i < 65536; i++) {
        if (out.push(i) !== i + 1) throw Error("length");
    }
    if (out[65535] !== 65535) throw Error("last element");
    return out.length;
})

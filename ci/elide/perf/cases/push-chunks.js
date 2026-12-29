// Stagger six array streams at one push call site after a numeric append.
(() => {
    if ([].push(1.5) !== 1) throw new Error('numeric seed');
    const streams = [[], [], [], [], [], []];
    const chunks = Array.from({length: 32}, (_, i) => Uint8Array.of(i));
    for (let i = 0; i < 65536; i++) {
        const stream = i % streams.length;
        if (streams[stream].push(chunks[i & 31]) !== (i / 6 | 0) + 1) throw new Error('length');
    }
    let total = 0;
    for (let s = 0; s < streams.length; s++) {
        const a = streams[s];
        total += a.length;
        if (a[0] !== chunks[s] || a[a.length - 1] !== chunks[(s + (a.length - 1) * 6) & 31]) throw new Error('chunk order');
    }
    if (total !== 65536) throw new Error('total');
    return total;
})

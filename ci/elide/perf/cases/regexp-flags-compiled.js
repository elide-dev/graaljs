(() => {
    const re = /a.b/gim;
    return () => {
        let n = 0;
        for (let i = 0; i < 10000; i++) {
            if (re.flags === 'gim' && re.global) n++;
        }
        if (n !== 10000) throw Error("flags");
        return n;
    };
})()

// Each literal site is evaluated once so the matcher is still lazy on the first flag read.
(() => {
    let next = 0;
    return () => {
        let count = 0;
        for (let i = 0; i < 400; i++) {
            const source = 'plain' + (++next);
            const re = eval('/' + source + '/');
            if (re.flags !== '' || String(re) !== '/' + source + '/') throw Error('flags');
            count++;
        }
        return count;
    };
})()

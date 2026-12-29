// Nested rows with recurring field names. Values still require ordinary decoding.
(() => {
    const line = '{"id":23,"label":"north","active":true,"rate":0,"score":3,"group":"ok","meta":{"flag":null,"value":5}}';
    const text = '[' + Array(256).fill(line).join(',') + ']';
    return () => {
        let sum = 0;
        for (let i = 0; i < 48; i++) {
            const rows = JSON.parse(text);
            sum += rows[255].meta.value + rows[0].score + rows.length;
        }
        if (sum !== 48 * 264) throw Error("parse");
        return sum;
    };
})()

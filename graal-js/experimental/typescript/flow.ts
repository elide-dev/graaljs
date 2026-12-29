const rows = [{ value: 20 }, { value: -1 }, { value: 22 }];
const positive = (n: number): boolean => n > 0;
let total: number = 0;
for (let i = 0; i < rows.length; i++) {
    const value = rows[i].value;
    if (!positive(value)) continue;
    total = total + value;
}
total

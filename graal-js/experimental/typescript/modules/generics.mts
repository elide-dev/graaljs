interface Result<T> { value: T }
type Reply<T> = Promise<Result<T>>;

async function load<T>(value: T): Reply<T> {
    return { value };
}

const read = async <T,>(reply: Reply<T>): Promise<T> => (await reply).value;
export const answer = await read<number>(load<number>(42));
console.log(answer);

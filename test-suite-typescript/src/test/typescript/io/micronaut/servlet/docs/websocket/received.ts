import { Assertions } from "java:org.junit.jupiter.api";

/**
 * Waits until the messages have arrived, and fails if they do not, or if there are others.
 */
export async function received(client: { getReplies(): string[] }, ...messages: string[]): Promise<void> {
    const expected = JSON.stringify(messages);
    // as JSON, so that each message is compared on its own
    const actual = () => JSON.stringify([...client.getReplies()]);
    for (let i = 0; i < 150 && actual() !== expected; i++) {
        await new Promise(resolve => setTimeout(resolve, 100));
    }
    Assertions.assertEquals(expected, actual());
}

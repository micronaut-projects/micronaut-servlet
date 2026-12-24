import { Assertions } from "java:org.junit.jupiter.api";

/**
 * Waits until the messages have arrived, and fails if they do not, or if there are others.
 */
export async function received(client: { getReplies(): string[] }, ...messages: string[]): Promise<void> {
    const expected = messages.join();
    for (let i = 0; i < 150 && client.getReplies().join() !== expected; i++) {
        await new Promise(resolve => setTimeout(resolve, 100));
    }
    Assertions.assertEquals(expected, client.getReplies().join());
}

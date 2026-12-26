import { Introspected } from "java:io.micronaut.core.annotation";
import type { int } from "micronaut";

@Introspected
export class Person {

    // Jackson calls the constructor without arguments
    constructor();
    constructor(name: string, age: int);
    constructor(public name: string = "", public age: int = 0) {
    }
}

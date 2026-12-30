// tag::imports[]
import { BeanCreatedEvent, BeanCreatedEventListener } from "java:io.micronaut.context.event";
import { Undertow } from "java:io.undertow";
import { Singleton } from "java:jakarta.inject";
// end::imports[]
import { Requires } from "java:io.micronaut.context.annotation";

@Requires({ property: "spec.name", value: "UndertowServerCustomizerTest" })
// tag::class[]
@Singleton
export class UndertowServerCustomizer implements BeanCreatedEventListener<Undertow.Builder> {

    onCreated(event: BeanCreatedEvent<Undertow.Builder>): Undertow.Builder {
        const undertowBuilder = event.getBean();
        // perform customizations, for example:
        undertowBuilder.setIoThreads(2);
        return undertowBuilder;
    }
}
// end::class[]

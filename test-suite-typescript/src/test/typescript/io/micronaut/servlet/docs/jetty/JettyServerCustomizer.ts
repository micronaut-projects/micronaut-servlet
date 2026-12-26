// tag::imports[]
import { BeanCreatedEvent, BeanCreatedEventListener } from "java:io.micronaut.context.event";
import { Singleton } from "java:jakarta.inject";
import { Server } from "java:org.eclipse.jetty.server";
// end::imports[]
import { Requires } from "java:io.micronaut.context.annotation";

@Requires({ property: "spec.name", value: "JettyServerCustomizerTest" })
// tag::class[]
@Singleton
export class JettyServerCustomizer implements BeanCreatedEventListener<Server> {

    onCreated(event: BeanCreatedEvent<Server>): Server {
        const jettyServer = event.getBean();
        // perform customizations, for example:
        jettyServer.setStopTimeout(5000);
        return jettyServer;
    }
}
// end::class[]

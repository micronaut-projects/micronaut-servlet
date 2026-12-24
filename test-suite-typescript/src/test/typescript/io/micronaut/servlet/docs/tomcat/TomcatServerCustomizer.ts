// tag::imports[]
import { BeanCreatedEvent, BeanCreatedEventListener } from "java:io.micronaut.context.event";
import { Singleton } from "java:jakarta.inject";
import { Tomcat } from "java:org.apache.catalina.startup";
// end::imports[]
import { Requires } from "java:io.micronaut.context.annotation";

@Requires({ property: "spec.name", value: "TomcatServerCustomizerTest" })
// tag::class[]
@Singleton
export class TomcatServerCustomizer implements BeanCreatedEventListener<Tomcat> {

    onCreated(event: BeanCreatedEvent<Tomcat>): Tomcat {
        const tomcat = event.getBean();
        // perform customizations, for example:
        tomcat.getServer().setUtilityThreads(2);
        return tomcat;
    }
}
// end::class[]

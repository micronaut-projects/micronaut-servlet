package io.micronaut.servlet.docs.tomcat

// tag::imports[]
import io.micronaut.context.event.BeanCreatedEvent
import io.micronaut.context.event.BeanCreatedEventListener
import org.apache.catalina.startup.Tomcat
import jakarta.inject.Singleton
// end::imports[]
import io.micronaut.context.annotation.Requires

@Requires(property = "spec.name", value = "TomcatServerCustomizerTest")
// tag::class[]
@Singleton
class TomcatServerCustomizer extends BeanCreatedEventListener[Tomcat]:

  override def onCreated(event: BeanCreatedEvent[Tomcat]): Tomcat =
    val tomcat = event.getBean
    // perform customizations, for example:
    tomcat.getServer.setUtilityThreads(2)
    tomcat
// end::class[]

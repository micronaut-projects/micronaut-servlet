package io.micronaut.servlet.docs.war

// tag::class[]
import io.micronaut.context.ApplicationContext
import io.micronaut.context.ApplicationContextBuilder
import io.micronaut.servlet.engine.initializer.MicronautServletInitializer
import jakarta.servlet.ServletContext

class CustomInitializer extends MicronautServletInitializer:

  override protected def buildApplicationContext(ctx: ServletContext): ApplicationContextBuilder =
    ApplicationContext
      .builder()
      .overrideConfigLocations(
        "file:/tmp",
        "classpath:/some/path"
      )
      .classLoader(ctx.getClassLoader)
      .singletons(ctx)
// end::class[]

package io.micronaut.servlet.docs.war

import io.micronaut.context.ApplicationContext
import io.micronaut.servlet.engine.DefaultMicronautServlet
import jakarta.servlet.FilterRegistration
import jakarta.servlet.ServletContext
import jakarta.servlet.ServletRegistration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test

import java.lang.reflect.Proxy
import java.util
import java.util.Collections
import scala.collection.concurrent.TrieMap
import scala.jdk.CollectionConverters.*
import scala.reflect.ClassTag
import scala.util.Using

/**
 * Exercises the initializer shown in the WAR deployment section of the guide, so the documented
 * sources are real, compiled and covered. The container is stood in for by a `ServletContext`
 * proxy, and the configuration under `classpath:/some/path` is found through the
 * overridden locations.
 */
class CustomInitializerTest:

  @Test
  def theInitializerReadsConfigurationFromTheOverriddenLocations(): Unit =
    val context = servletContext()

    CustomInitializer().onStartup(util.Set.of(), context)

    val applicationContext =
      context.getAttribute(DefaultMicronautServlet.CONTEXT_ATTRIBUTE).asInstanceOf[ApplicationContext]
    assertNotNull(applicationContext)
    Using.resource(applicationContext): applicationContext =>
      assertEquals(
        "classpath:/some/path",
        applicationContext.getProperty("custom.initializer.location", classOf[String]).orElse(null)
      )

  private def servletContext(): ServletContext =
    val attributes = TrieMap.empty[String, AnyRef]
    proxy[ServletContext]:
      case ("addFilter", _) => proxy[FilterRegistration.Dynamic](PartialFunction.empty)
      case ("addServlet", _) => proxy[ServletRegistration.Dynamic](PartialFunction.empty)
      case ("getAttribute", Seq(name: String)) => attributes.getOrElse(name, null)
      case ("getAttributeNames", _) => attributes.keysIterator.asJavaEnumeration
      case ("getClassLoader", _) => getClass.getClassLoader
      case ("getContextPath", _) => ""
      case ("setAttribute", Seq(name: String, value: AnyRef)) =>
        attributes(name) = value
        null

  /** A proxy that answers the calls the handler knows, and returns a default value for the others. */
  private def proxy[T](handler: PartialFunction[(String, Seq[Any]), AnyRef])(using tag: ClassTag[T]): T =
    Proxy.newProxyInstance(
      getClass.getClassLoader,
      Array(tag.runtimeClass),
      (_, method, args) =>
        val arguments: Seq[Any] = if args == null then Seq.empty else args.toSeq
        handler.applyOrElse((method.getName, arguments), _ => defaultValue(method.getReturnType))
    ).asInstanceOf[T]

  private def defaultValue(returnType: Class[?]): AnyRef =
    if returnType == classOf[Boolean] then java.lang.Boolean.FALSE
    else if returnType == classOf[Int] then Integer.valueOf(0)
    else if classOf[util.Set[?]].isAssignableFrom(returnType) then Collections.emptySet()
    else null

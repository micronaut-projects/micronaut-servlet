package io.micronaut.servlet.docs.servletapi

import io.micronaut.core.annotation.Introspected

import scala.beans.BeanProperty

@Introspected
case class Person(@BeanProperty name: String, @BeanProperty age: Int)

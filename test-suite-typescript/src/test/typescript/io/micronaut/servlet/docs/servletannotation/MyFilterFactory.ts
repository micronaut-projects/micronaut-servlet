// tag::class[]
import { Factory } from "java:io.micronaut.context.annotation";
import { Order } from "java:io.micronaut.core.annotation";
import { Ordered } from "java:io.micronaut.core.order";
import { ServletFilterBean } from "java:io.micronaut.servlet.api.annotation";
import { Filter, FilterChain, GenericFilter, ServletRequest, ServletResponse } from "java:jakarta.servlet";
// end::class[]
import { Requires } from "java:io.micronaut.context.annotation";

// tag::class[]

export class RunFirstFilter extends GenericFilter {

    constructor() {
        super();
    }

    override doFilter(request: ServletRequest, response: ServletResponse, chain: FilterChain): void {
        request.setAttribute("runFirst", true);
        chain.doFilter(request, response);
    }
}
// end::class[]

@Requires({ property: "spec.name", value: "MyFilterFactoryTest" })
// tag::class[]

@Factory // <1>
export class MyFilterFactory {

    @ServletFilterBean({
        filterName: "another", // <2>
        value: ["/extra-filter/*", "${my.filter.mapping}"] // <3>
    })
    @Order(Ordered.HIGHEST_PRECEDENCE) // <4>
    myOtherFilter(): Filter {
        return new RunFirstFilter();
    }
}
// end::class[]

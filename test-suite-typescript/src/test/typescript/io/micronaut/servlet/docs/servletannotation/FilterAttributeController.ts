import { Requires } from "java:io.micronaut.context.annotation";
import { MediaType } from "java:io.micronaut.http";
import { Controller, Get } from "java:io.micronaut.http.annotation";
import { HttpServletRequest } from "java:jakarta.servlet.http";

// Reports whether the filter registered by MyFilterFactory ran for the request, so the documented mappings and order
// can be asserted.
@Requires({ property: "spec.name", value: "MyFilterFactoryTest" })
@Controller
export class FilterAttributeController {

    @Get({ value: "/extra-filter/attribute", produces: MediaType.TEXT_PLAIN })
    extraFilter(request: HttpServletRequest): string {
        return String(request.getAttribute("runFirst"));
    }

    @Get({ value: "/mapped-filter/attribute", produces: MediaType.TEXT_PLAIN })
    mappedFilter(request: HttpServletRequest): string {
        return String(request.getAttribute("runFirst"));
    }

    @Get({ value: "/unfiltered/attribute", produces: MediaType.TEXT_PLAIN })
    unfiltered(request: HttpServletRequest): string {
        return String(request.getAttribute("runFirst"));
    }
}

package com.example.shortener.api;

import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Schema;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Documents the code path parameter. */
@Target(ElementType.PARAMETER)
@Retention(RetentionPolicy.RUNTIME)
@Parameter(name = "code", in = ParameterIn.PATH, required = true, example = "spring-sale",
        description = "The link's code, which is case-sensitive. A value that does not match the pattern cannot be a "
                + "code and gets 404.\n\n"
                + "The exception is a path that the service rejects as unsafe or malformed before it looks at the "
                + "code. It gets 400 (`malformed-request`). This includes any path with an encoded slash (`%2F`), "
                + "backslash (`%5C`), full stop (`%2E`) or null character (`%00`).",
        schema = @Schema(type = "string", minLength = 3, maxLength = 32, pattern = OpenApiConfig.CODE_PATTERN))
public @interface CodeParameter {
}

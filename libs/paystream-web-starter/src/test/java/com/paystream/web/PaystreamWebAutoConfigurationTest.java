package com.paystream.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.paystream.web.testapp.TestApplication;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(
        classes = TestApplication.class,
        properties = "spring.jackson.deserialization.fail-on-unknown-properties=true")
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class PaystreamWebAutoConfigurationTest {

    @Autowired MockMvc mvc;
    @Autowired MeterRegistry meters;

    @Test
    void generatesRequestIdWhenAbsent() throws Exception {
        mvc.perform(get("/business-error"))
                .andExpect(header().string(RequestIdFilter.HEADER, startsWith("req_")));
    }

    @Test
    void propagatesWellFormedRequestId() throws Exception {
        mvc.perform(get("/business-error").header(RequestIdFilter.HEADER, "abc-123"))
                .andExpect(header().string(RequestIdFilter.HEADER, "abc-123"))
                .andExpect(jsonPath("$.request_id").value("abc-123"));
    }

    @Test
    void replacesMalformedRequestId() throws Exception {
        mvc.perform(get("/business-error").header(RequestIdFilter.HEADER, "bad id\nINJECTED"))
                .andExpect(header().string(RequestIdFilter.HEADER, startsWith("req_")));
    }

    @Test
    void retryLaterErrorsCarryRetryAfterInWholeSecondsRoundedUp() throws Exception {
        mvc.perform(get("/in-progress"))
                .andExpect(status().isConflict())
                .andExpect(header().string("Retry-After", "1"))
                .andExpect(jsonPath("$.code").value("REQUEST_IN_PROGRESS"));
        mvc.perform(get("/business-error")).andExpect(header().doesNotExist("Retry-After"));
    }

    @Test
    void businessErrorBecomesProblemJson() throws Exception {
        mvc.perform(get("/business-error"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("PAYMENT_EXPIRED"))
                .andExpect(
                        jsonPath("$.type")
                                .value("https://docs.paystream.dev/errors/payment-expired"))
                .andExpect(jsonPath("$.status").value(422))
                .andExpect(jsonPath("$.detail").value("Payment expired at 10:45."))
                .andExpect(jsonPath("$.request_id", startsWith("req_")));
    }

    @Test
    void validationErrorsListFieldsInSnakeCase() throws Exception {
        mvc.perform(
                        post("/things")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"merchantReference\":\"\",\"amount\":-5}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.errors.length()").value(2))
                .andExpect(jsonPath("$.errors[?(@.field == 'merchant_reference')]").exists())
                .andExpect(jsonPath("$.errors[?(@.field == 'amount')]").exists());
    }

    @Test
    void malformedJsonIsValidationFailure() throws Exception {
        mvc.perform(post("/things").contentType(MediaType.APPLICATION_JSON).content("{not json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    @Test
    void frameworkErrorsUseTheSameContract() throws Exception {
        mvc.perform(get("/does-not-exist"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
        mvc.perform(post("/business-error"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.code").value("METHOD_NOT_ALLOWED"));
    }

    @Test
    void unexpectedErrorsDoNotLeakInternals() throws Exception {
        mvc.perform(get("/bug"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
                .andExpect(content().string(not(containsString("hunter2"))))
                .andExpect(content().string(not(containsString("IllegalStateException"))));
    }

    @Test
    void databaseUnavailableIs503WithRetryAfterAndNoInternals(CapturedOutput output)
            throws Exception {
        double before = meters.counter("paystream.http.unavailable", "cause", "db").count();
        mvc.perform(get("/db-down"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Retry-After", "1"))
                .andExpect(jsonPath("$.code").value("SERVICE_UNAVAILABLE"))
                .andExpect(jsonPath("$.detail", containsString("Idempotency-Key")))
                .andExpect(content().string(not(containsString("mysql.internal"))))
                .andExpect(content().string(not(containsString("SQLTransient"))));
        assertThat(meters.counter("paystream.http.unavailable", "cause", "db").count())
                .isEqualTo(before + 1);
        // one WARN line, no stack trace: an outage must not flood the log
        assertThat(output.getAll())
                .contains("Database unavailable, answered 503")
                .doesNotContain("\tat com.paystream.web.testapp");
    }

    @Test
    void nonTransientSqlErrorIsStill500() throws Exception {
        mvc.perform(get("/sql-syntax"))
                .andExpect(status().isInternalServerError())
                .andExpect(header().doesNotExist("Retry-After"))
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"));
    }

    @Test
    void unknownFieldIsNamedButItsValueIsNeverEchoed(CapturedOutput output) throws Exception {
        mvc.perform(
                        post("/things")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"merchantReference\":\"r\",\"amount\":5,"
                                                + "\"cardNumber\":\"4242424242424242\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.errors[0].field").value("cardNumber"))
                .andExpect(jsonPath("$.errors[0].message").value("is not a recognized field"))
                .andExpect(content().string(not(containsString("4242"))));
        assertThat(output.getAll()).doesNotContain("4242424242424242");
    }

    @Test
    void wrongTypeIsNamed() throws Exception {
        mvc.perform(
                        post("/things")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"merchantReference\":\"r\",\"amount\":\"lots\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors[0].field").value("amount"))
                .andExpect(jsonPath("$.errors[0].message").value("has an invalid value"))
                .andExpect(content().string(not(containsString("lots"))));
    }

    @Test
    void rejectedValuesAreNotLogged(CapturedOutput output) throws Exception {
        mvc.perform(
                        post("/things")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"merchantReference\":\"\",\"amount\":-987654321}"))
                .andExpect(status().isBadRequest());
        assertThat(output.getAll()).contains("invalid fields").doesNotContain("-987654321");
    }
}

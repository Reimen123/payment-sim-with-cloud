package lv.practice.paymentsim;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
class PaymentControllerTest {

    private static final String VALID_BODY = """
            {"amountCents":1999,"currency":"EUR","acquirer":"%s",
             "debtor":{"name":"Anna Berzina","iban":"LV80BANK0000435195001"},
             "creditor":{"name":"Nordic Travel AS","iban":"NO9386011117947"},
             "reference":"INV-1001"}
            """;

    @Autowired
    private MockMvc mvc;

    @AfterEach
    void resetFailureRates() throws Exception {
        mvc.perform(post("/chaos/failure-rate").param("rate", "0"));
        mvc.perform(post("/chaos/failure-rate").param("rate", "0").param("type", "error"));
    }

    @Test
    void createsApprovedPayment() throws Exception {
        mvc.perform(post("/payments")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(VALID_BODY.formatted("acq-a")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"))
                .andExpect(jsonPath("$.creditor.iban").value("NO9386011117947"))
                .andExpect(jsonPath("$.reference").value("INV-1001"));
    }

    @Test
    void sameIdempotencyKeyReturnsTheSamePayment() throws Exception {
        String key = java.util.UUID.randomUUID().toString();

        String first = mvc.perform(post("/payments")
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(VALID_BODY.formatted("acq-a")))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String second = mvc.perform(post("/payments")
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(VALID_BODY.formatted("acq-a")))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        org.junit.jupiter.api.Assertions.assertEquals(
                com.jayway.jsonpath.JsonPath.<String>read(first, "$.id"),
                com.jayway.jsonpath.JsonPath.<String>read(second, "$.id"));
    }

    @Test
    void reusingAnIdempotencyKeyForADifferentPaymentGives422() throws Exception {
        String key = java.util.UUID.randomUUID().toString();
        mvc.perform(post("/payments")
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(VALID_BODY.formatted("acq-a")))
                .andExpect(status().isOk());

        mvc.perform(post("/payments")
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(VALID_BODY.formatted("acq-a").replace("1999", "2999")))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.error").exists());
    }

    @Test
    void rejectsInvalidAmountAndIban() throws Exception {
        String body = """
                {"amountCents":-5,"currency":"EUR","acquirer":"acq-a",
                 "debtor":{"name":"Anna Berzina","iban":"123"},
                 "creditor":{"name":"Nordic Travel AS","iban":"NO9386011117947"}}
                """;

        mvc.perform(post("/payments").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("validation failed"))
                .andExpect(jsonPath("$.fields.amountCents").exists())
                .andExpect(jsonPath("$.fields['debtor.iban']").exists());
    }

    @Test
    void rejectsMissingDebtor() throws Exception {
        String body = """
                {"amountCents":1999,"currency":"EUR","acquirer":"acq-a",
                 "creditor":{"name":"Nordic Travel AS","iban":"NO9386011117947"}}
                """;

        mvc.perform(post("/payments").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fields.debtor").exists());
    }

    @Test
    void rejectsValueDateInThePast() throws Exception {
        String body = """
                {"amountCents":1999,"currency":"EUR","acquirer":"acq-a","valueDate":"2020-01-01",
                 "debtor":{"name":"Anna Berzina","iban":"LV80BANK0000435195001"},
                 "creditor":{"name":"Nordic Travel AS","iban":"NO9386011117947"}}
                """;

        mvc.perform(post("/payments").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fields.valueDate").exists());
    }

    @Test
    void rejectsMalformedJson() throws Exception {
        mvc.perform(post("/payments").contentType(MediaType.APPLICATION_JSON).content("not json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").exists());
    }

    @Test
    void failsOverToAnotherAcquirerWhenThePreferredOneIsDown() throws Exception {
        mvc.perform(post("/chaos/failure-rate").param("rate", "1").param("acquirer", "acq-b").param("type", "error"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.errorByAcquirer['acq-b']").value(1.0));

        mvc.perform(post("/payments").contentType(MediaType.APPLICATION_JSON).content(VALID_BODY.formatted("acq-b")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"))
                .andExpect(jsonPath("$.acquirer").value("acq-a"));
    }

    @Test
    void failureCanBeInjectedForOneAcquirerOnly() throws Exception {
        mvc.perform(post("/chaos/failure-rate").param("rate", "1").param("acquirer", "acq-b"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.byAcquirer['acq-b']").value(1.0));

        mvc.perform(post("/payments").contentType(MediaType.APPLICATION_JSON).content(VALID_BODY.formatted("acq-b")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DECLINED"));

        mvc.perform(post("/payments").contentType(MediaType.APPLICATION_JSON).content(VALID_BODY.formatted("acq-a")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"));
    }
}

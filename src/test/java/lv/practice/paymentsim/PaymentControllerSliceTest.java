package lv.practice.paymentsim;

import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(PaymentController.class)
class PaymentControllerSliceTest {

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private PaymentService paymentService;

    @MockitoBean
    private AcquirerClient acquirerClient;

    @Test
    void badIbanReturns400AndNeverCallsTheService() throws Exception {
        String body = """
                {"amountCents":1999,"currency":"EUR","acquirer":"acq-a",
                 "debtor":{"name":"Anna Berzina","iban":"abc"},
                 "creditor":{"name":"Nordic Travel AS","iban":"NO9386011117947"}}
                """;
        mvc.perform(post("/payments")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.fields['debtor.iban']").value("must look like an IBAN, e.g. LV80BANK0000435195001"));

        verifyNoInteractions(paymentService);
    }
}
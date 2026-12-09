package com.ofds;

import com.ofds.model.Order;
import com.ofds.model.OrderStatus;
import com.ofds.model.PaymentStatus;
import com.ofds.repository.DeliveryPartnerRepository;
import com.ofds.repository.OrderRepository;
import com.ofds.repository.PaymentRepository;
import com.ofds.service.PaymentSimulator;
import com.ofds.service.RestaurantService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "OFDS_TEST_DB_URL", matches = "jdbc:postgresql://.+/ofds_test")
class OrderWorkflowTest {
    private static final Pattern CSRF = Pattern.compile("name=\"_csrf\" value=\"([^\"]+)\"");
    private static final Pattern ORDER_ID = Pattern.compile("const ORDER_ID\\s*=\\s*(\\d+)");

    @Autowired private MockMvc mvc;
    @Autowired private OrderRepository orders;
    @Autowired private PaymentRepository payments;
    @Autowired private DeliveryPartnerRepository partners;
    @Autowired private RestaurantService restaurants;
    @MockBean private PaymentSimulator simulator;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> System.getenv("OFDS_TEST_DB_URL"));
    }

    @Test
    void failedPaymentCanBeRetriedWithoutExposingUnpaidOrderToKitchen() throws Exception {
        var customer = login("alex");
        var owner = login("daniel");
        var driver = login("ravi");
        long id = checkout(customer, "UPI");
        String kitchen = "/owner/restaurant/1/orders";

        mvc.perform(get(kitchen).session(owner)).andExpect(content().string(
                org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("/owner/order/" + id + "/accept"))));
        mvc.perform(submit(owner, "/owner/order/" + id + "/accept").param("restaurantId", "1"))
                .andExpect(status().isConflict());
        mvc.perform(post("/payment/process").session(customer).param("orderId", "" + id)
                .param("cardOrUpiInput", "paid@upi")).andExpect(status().isForbidden());

        when(simulator.succeeds("paid@upi")).thenReturn(true);
        mvc.perform(payment(customer, id, "fail@upi")).andExpect(jsonPath("$.status").value("failed"));
        assertThat(orders.findById(id).orElseThrow().getPayment().getPaymentStatus()).isEqualTo(PaymentStatus.FAILED);
        mvc.perform(get(kitchen).session(owner)).andExpect(content().string(
                org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("/owner/order/" + id + "/accept"))));
        mvc.perform(payment(customer, id, "paid@upi")).andExpect(jsonPath("$.status").value("success"));
        mvc.perform(payment(customer, id, "paid@upi")).andExpect(status().isBadRequest());

        accept(owner, id);
        mvc.perform(submit(driver, "/delivery/order/" + id + "/accept")).andExpect(status().is3xxRedirection());
        mvc.perform(submit(driver, "/delivery/order/" + id + "/deliver")).andExpect(status().is3xxRedirection());
        Order delivered = orders.findById(id).orElseThrow();
        assertThat(delivered.getStatus()).isEqualTo(OrderStatus.DELIVERED);
        assertThat(delivered.getPayment().getPaymentStatus()).isEqualTo(PaymentStatus.COMPLETED);
        assertThat(partners.findByEmail("ravi@ofds.com").orElseThrow().isAvailabilityStatus()).isTrue();
    }

    @Test
    void adminAssignmentAndCompetingClaimsUseTheSameDispatchRules() throws Exception {
        var customer = login("alex");
        var owner = login("daniel");
        var admin = login("admin");
        var ravi = login("ravi");
        var priya = login("priya");
        var partner = partners.findByEmail("priya@ofds.com").orElseThrow();

        when(simulator.succeeds("paid@upi")).thenReturn(true);
        long assigned = checkout(customer, "UPI");
        mvc.perform(payment(customer, assigned, "paid@upi")).andExpect(jsonPath("$.status").value("success"));
        accept(owner, assigned);
        mvc.perform(submit(admin, "/admin/orders/" + assigned + "/assign")
                .param("partnerId", partner.getUserId().toString())).andExpect(status().is3xxRedirection());
        assertThat(orders.findById(assigned).orElseThrow().getStatus()).isEqualTo(OrderStatus.OUT_FOR_DELIVERY);
        assertThat(partners.findById(partner.getUserId()).orElseThrow().isAvailabilityStatus()).isFalse();
        mvc.perform(submit(priya, "/delivery/order/" + assigned + "/deliver")).andExpect(status().is3xxRedirection());
        assertThat(partners.findById(partner.getUserId()).orElseThrow().isAvailabilityStatus()).isTrue();

        long contested = checkout(customer, "UPI");
        mvc.perform(payment(customer, contested, "paid@upi")).andExpect(jsonPath("$.status").value("success"));
        accept(owner, contested);
        var first = submit(ravi, "/delivery/order/" + contested + "/accept");
        var second = submit(priya, "/delivery/order/" + contested + "/accept");
        var firstClaim = sendAsync(first);
        var secondClaim = sendAsync(second);
        assertThat(java.util.List.of(firstClaim.get(), secondClaim.get()))
                .containsExactlyInAnyOrder(302, 409);
        Order claimed = orders.findById(contested).orElseThrow();
        var winner = claimed.getDeliveryPartner().getUserId().equals(partner.getUserId()) ? priya : ravi;
        mvc.perform(submit(winner, "/delivery/order/" + contested + "/deliver")).andExpect(status().is3xxRedirection());
    }

    @Test
    void invalidCartsDoNotPersistAnOrder() throws Exception {
        var customer = login("alex");
        long before = orders.count();
        long paymentsBefore = payments.count();
        String unavailable = restaurants.addMenuItem(1L, "Unavailable test item", 50, false).getItemId().toString();
        var invalid = java.util.List.of(
                checkoutForm(customer, "UPI"),
                checkoutForm(customer, "UPI").param("itemIds", "1").param("quantities", "0"),
                checkoutForm(customer, "UPI").param("itemIds", "1", "2").param("quantities", "1"),
                checkoutForm(customer, "UPI").param("itemIds", "999999").param("quantities", "1"),
                checkoutForm(customer, "UPI").param("itemIds", unavailable).param("quantities", "1"),
                checkoutForm(customer, "UPI").param("itemIds", "5").param("quantities", "1"));
        for (var request : invalid) {
            mvc.perform(request).andExpect(redirectedUrl("/customer/restaurant/1/menu?error=true"))
                    .andExpect(flash().attributeExists("cartError"));
        }
        assertThat(orders.count()).isEqualTo(before);
        assertThat(payments.count()).isEqualTo(paymentsBefore);
    }

    @Test
    void concurrentSignupCreatesOneAccount() throws Exception {
        String email = UUID.randomUUID() + "@example.test";
        var customer = registration(new MockHttpSession(), email, "CUSTOMER");
        var driver = registration(new MockHttpSession(), email, "DELIVERY_PARTNER");
        var first = sendAsync(customer);
        var second = sendAsync(driver);
        assertThat(java.util.List.of(first.get(), second.get())).containsExactlyInAnyOrder(302, 200);
    }

    @Test
    void duplicateSignupReportsAnErrorAcrossRoles() throws Exception {
        var session = new MockHttpSession();
        String email = UUID.randomUUID() + "@example.test";
        mvc.perform(registration(session, email, "CUSTOMER")).andExpect(redirectedUrl("/login?registered=true"));
        for (String role : java.util.List.of("CUSTOMER", "DELIVERY_PARTNER")) {
            mvc.perform(registration(session, email, role))
                    .andExpect(status().isOk())
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("An account with this email already exists.")));
        }
    }

    private MockHttpSession login(String account) throws Exception {
        var session = new MockHttpSession();
        var result = mvc.perform(submit(session, "/login")
                .param("username", account + "@ofds.com")
                .param("password", account.equals("admin") ? "admin123" : "pass123"))
                .andExpect(status().is3xxRedirection()).andReturn();
        assertThat(result.getResponse().getRedirectedUrl()).doesNotContain("error");
        return (MockHttpSession) result.getRequest().getSession(false);
    }

    private MockHttpServletRequestBuilder submit(MockHttpSession session, String path) throws Exception {
        MvcResult page = mvc.perform(get("/login").session(session)).andReturn();
        var match = CSRF.matcher(page.getResponse().getContentAsString());
        assertThat(match.find()).isTrue();
        return post(path).session(session).param("_csrf", match.group(1));
    }

    private MockHttpServletRequestBuilder checkoutForm(MockHttpSession session, String method) throws Exception {
        return submit(session, "/payment/checkout").param("restaurantId", "1").param("paymentMethod", method);
    }

    private long checkout(MockHttpSession session, String method) throws Exception {
        var result = mvc.perform(checkoutForm(session, method).param("itemIds", "1").param("quantities", "1"))
                .andExpect(status().is3xxRedirection()).andReturn();
        var page = mvc.perform(get(result.getResponse().getRedirectedUrl()).session(session))
                .andExpect(status().isOk()).andReturn();
        var match = ORDER_ID.matcher(page.getResponse().getContentAsString());
        assertThat(match.find()).isTrue();
        return Long.parseLong(match.group(1));
    }

    private MockHttpServletRequestBuilder payment(MockHttpSession session, long id, String fakeInput) throws Exception {
        return submit(session, "/payment/process").param("orderId", "" + id).param("cardOrUpiInput", fakeInput);
    }

    private void accept(MockHttpSession session, long id) throws Exception {
        mvc.perform(submit(session, "/owner/order/" + id + "/accept").param("restaurantId", "1"))
                .andExpect(status().is3xxRedirection());
    }

    private MockHttpServletRequestBuilder registration(MockHttpSession session, String email, String role) throws Exception {
        return submit(session, "/register").param("email", email).param("role", role)
                .param("name", "Test User").param("phone", "9000000001").param("password", "fake-password");
    }

    private CompletableFuture<Integer> sendAsync(MockHttpServletRequestBuilder request) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return mvc.perform(request).andReturn().getResponse().getStatus();
            } catch (Exception e) {
                throw new java.util.concurrent.CompletionException(e);
            }
        });
    }
}

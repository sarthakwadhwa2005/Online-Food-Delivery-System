package com.ofds.controller;

import com.ofds.model.*;
import com.ofds.repository.PaymentRepository;
import com.ofds.pattern.observer.OrderNotifier;
import com.ofds.service.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.stereotype.Controller;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.util.List;
import java.util.Map;

/**
 * MockPaymentController simulates a real payment gateway experience:
 * 1. /payment/checkout  – Shows the payment page (card form / UPI / wallet)
 * 2. /payment/process   – AJAX endpoint that simulates processing delay + result
 */
@Controller
@RequestMapping("/payment")
public class MockPaymentController {

    @Autowired private UserService userService;
    @Autowired private RestaurantService restaurantService;
    @Autowired private OrderService orderService;
    @Autowired private PaymentRepository paymentRepository;
    @Autowired private OrderNotifier orderNotifier;
    @Autowired private PaymentSimulator paymentSimulator;

    /**
     * Step 1 – Build the order and redirect to checkout page.
     * Called when customer clicks "Proceed to Pay" on menu page.
     */
    @PostMapping("/checkout")
    public String checkout(@RequestParam Long restaurantId,
                           @RequestParam(required = false) List<Long> itemIds,
                           @RequestParam(required = false) List<Integer> quantities,
                           @RequestParam PaymentMethod paymentMethod,
                           @AuthenticationPrincipal UserDetails ud,
                           RedirectAttributes redirect) {
        try {
            Customer customer = userService.findCustomerByEmail(ud.getUsername()).orElseThrow();
            Order order = orderService.placeOrder(customer, restaurantId,
                    itemIds, quantities, paymentMethod, restaurantService);

            return "redirect:/payment/checkout/" + order.getOrderId();
        } catch (IllegalArgumentException e) {
            redirect.addFlashAttribute("cartError", e.getMessage());
            return "redirect:/customer/restaurant/" + restaurantId + "/menu?error=true";
        }
    }

    @GetMapping("/checkout/{id}")
    @Transactional(readOnly = true)
    public String resumeCheckout(@PathVariable Long id, @AuthenticationPrincipal UserDetails ud, Model model) {
        Customer customer = userService.findCustomerByEmail(ud.getUsername()).orElseThrow();
        Order order = orderService.getCustomerOrder(id, customer);
        if (order.getStatus() != OrderStatus.PLACED || order.getPayment() == null || order.getPayment().verifyPayment()) {
            return "redirect:/customer/order/" + id;
        }
        model.addAttribute("order", order);
        model.addAttribute("paymentMethod", order.getPayment().getMethod());
        model.addAttribute("customer", customer);
        return "payment/checkout";
    }

    /**
     * Step 2 – AJAX endpoint simulating payment processing.
     * 90% success rate. Returns JSON {status: "success"|"failed"}.
     */
    @PostMapping("/process")
    @ResponseBody
    @Transactional
    public ResponseEntity<Map<String, Object>> process(
            @RequestParam Long orderId,
            @RequestParam String cardOrUpiInput,
            @AuthenticationPrincipal UserDetails ud) {

        Customer customer = userService.findCustomerByEmail(ud.getUsername()).orElseThrow();
        orderService.lockOrder(orderId);
        Order order = orderService.getCustomerOrder(orderId, customer);
        Payment payment = order.getPayment();

        if (order.getStatus() != OrderStatus.PLACED || payment == null || payment.verifyPayment()) {
            return ResponseEntity.badRequest().body(Map.of(
                    "status", "failed",
                    "message", "Payment has already been processed or is unavailable.",
                    "orderId", orderId));
        }

        if (payment.getAmount() != order.getTotalAmount()) {
            return ResponseEntity.badRequest().body(Map.of(
                    "status", "failed",
                    "message", "Payment amount does not match order total.",
                    "orderId", orderId));
        }

        boolean success = paymentSimulator.succeeds(cardOrUpiInput);
        if (success) payment.makePayment();
        else payment.refundPayment();
        paymentRepository.save(payment);
        if (success) orderNotifier.notifyObservers(order);

        return ResponseEntity.ok(Map.of(
            "status", success ? "success" : "failed",
            "orderId", orderId,
            "txnId", "TXN" + System.currentTimeMillis()
        ));
    }
}

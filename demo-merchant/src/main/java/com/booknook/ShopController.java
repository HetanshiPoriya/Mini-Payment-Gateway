package com.booknook;

import com.booknook.BookNookApplication.ShopProperties;
import com.booknook.TinyPayClient.Credentials;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.HtmlUtils;

@RestController
public class ShopController {

    record Book(String id, String title, String author, long price) {}

    /** The shop's own order. Only a verified webhook marks it paid; the redirect just shows a page. */
    static final class ShopOrder {
        final String number;
        final Book book;
        volatile String tinypayOrderId;
        volatile boolean paid;
        final List<String> log = new CopyOnWriteArrayList<>();

        ShopOrder(String number, Book book) {
            this.number = number;
            this.book = book;
        }
    }

    private static final List<Book> BOOKS = List.of(
            new Book("rain", "The Rain Ledger", "Mira Solanki", 49_900),
            new Book("lamps", "A Street of Small Lamps", "Dev Anand Rao", 34_900),
            new Book("salt", "Salt and Arithmetic", "Leela Farias", 62_500));

    private final TinyPayClient tinypay;
    private final ShopProperties properties;
    private final ObjectMapper json;
    private final Map<String, ShopOrder> byTinypayId = new ConcurrentHashMap<>();
    private final Set<String> seenEvents = ConcurrentHashMap.newKeySet();

    public ShopController(TinyPayClient tinypay, ShopProperties properties, ObjectMapper json) {
        this.tinypay = tinypay;
        this.properties = properties;
        this.json = json;
    }

    @GetMapping(value = "/", produces = MediaType.TEXT_HTML_VALUE)
    String shop() {
        StringBuilder list = new StringBuilder();
        for (Book b : BOOKS) {
            list.append("""
                    <li><div><h2>%s</h2><p>%s</p></div>
                    <form method="post" action="/buy"><input type="hidden" name="book" value="%s">
                    <button%s>Buy for %s</button></form></li>""".formatted(b.title(), b.author(), b.id(),
                    tinypay.credentials() == null ? " disabled" : "", rupees(b.price())));
        }
        String notice = tinypay.credentials() == null
                ? "<p class=\"notice\">Payments are starting up. Reload in a few seconds.</p>" : "";
        return page("BookNook", "<h1>New this week</h1>" + notice + "<ul class=\"books\">" + list + "</ul>");
    }

    @PostMapping("/buy")
    ResponseEntity<Void> buy(@RequestParam String book) {
        Credentials c = tinypay.credentials();
        Book chosen = BOOKS.stream().filter(b -> b.id().equals(book)).findFirst().orElse(null);
        if (c == null || chosen == null) {
            return redirect("/");
        }
        ShopOrder order = new ShopOrder("BN-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(), chosen);
        order.tinypayOrderId = tinypay.createOrder(order.number, chosen.price(), chosen.title());
        order.log.add("Order created");
        byTinypayId.put(order.tinypayOrderId, order);
        return redirect(properties.checkoutUrl() + "/checkout?order_id=" + order.tinypayOrderId + "&key_id="
                + c.keyId());
    }

    /** Anyone can type this URL, so nothing is believed until the signature checks out. */
    @GetMapping("/callback")
    ResponseEntity<Void> callback(@RequestParam("order_id") String orderId,
            @RequestParam("payment_id") String paymentId, @RequestParam String signature) {
        ShopOrder order = byTinypayId.get(orderId);
        if (order == null
                || !Signatures.redirectIsGenuine(tinypay.credentials().signingSecret(), orderId, paymentId, signature)) {
            return ResponseEntity.badRequest().build();
        }
        order.log.add("Customer returned with a valid signature");
        return redirect("/orders/" + orderId);
    }

    @PostMapping("/webhooks")
    ResponseEntity<Void> webhook(@RequestHeader("X-TinyPay-Timestamp") String timestamp,
            @RequestHeader("X-TinyPay-Signature") String signature, @RequestBody String rawBody)
            throws JsonProcessingException {
        Credentials c = tinypay.credentials();
        if (c == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        if (!Signatures.webhookIsGenuine(c.webhookSecret(), timestamp, rawBody, signature, Instant.now())) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        JsonNode event = json.readTree(rawBody);
        if (!seenEvents.add(event.get("id").asText())) {
            return ResponseEntity.ok().build(); // delivered twice: already handled
        }
        String type = event.get("type").asText();
        JsonNode payment = event.at("/data/payment");
        ShopOrder order = byTinypayId.get(payment.path("order_id").asText());
        if (order != null) {
            order.log.add("Webhook: " + type);
            if (type.equals("payment.captured") && payment.get("amount").asLong() == order.book.price()) {
                order.paid = true;
            }
        }
        return ResponseEntity.ok().build();
    }

    @GetMapping(value = "/orders/{id}", produces = MediaType.TEXT_HTML_VALUE)
    ResponseEntity<String> order(@PathVariable String id) {
        ShopOrder o = byTinypayId.get(id);
        if (o == null) {
            return ResponseEntity.status(404).body(page("Not found", "<h1>No such order</h1>"));
        }
        StringBuilder log = new StringBuilder();
        o.log.forEach(line -> log.append("<li>").append(HtmlUtils.htmlEscape(line)).append("</li>"));
        return ResponseEntity.ok(page("Order " + o.number, """
                %s<h1>%s</h1>
                <p>%s, %s. Order %s.</p>
                <h2>What the shop has been told</h2><ol>%s</ol>
                <p><a href="/">Back to the shop</a></p>""".formatted(
                o.paid ? "" : "<meta http-equiv=\"refresh\" content=\"3\">",
                o.paid ? "Paid. Your book is on its way." : "Waiting for payment confirmation",
                HtmlUtils.htmlEscape(o.book.title()), rupees(o.book.price()), o.number, log)));
    }

    /** For the end-to-end test. */
    @GetMapping("/api/orders/{id}")
    ResponseEntity<Map<String, Object>> orderStatus(@PathVariable String id) {
        ShopOrder o = byTinypayId.get(id);
        return o == null ? ResponseEntity.notFound().build()
                : ResponseEntity.ok(Map.of("number", o.number, "paid", o.paid, "log", o.log));
    }

    private static ResponseEntity<Void> redirect(String to) {
        return ResponseEntity.status(HttpStatus.SEE_OTHER).location(URI.create(to)).build();
    }

    private static String rupees(long paise) {
        return "₹" + paise / 100 + (paise % 100 == 0 ? "" : ".%02d".formatted(paise % 100));
    }

    private static String page(String title, String body) {
        return """
                <!doctype html><html lang="en"><head><meta charset="utf-8">
                <meta name="viewport" content="width=device-width, initial-scale=1"><title>%s</title>
                <link rel="stylesheet" href="/shop.css"></head><body>
                <header><a href="/">BookNook</a><span>A pretend bookshop. Nothing here is for sale.</span></header>
                <main>%s</main></body></html>""".formatted(HtmlUtils.htmlEscape(title), body);
    }
}

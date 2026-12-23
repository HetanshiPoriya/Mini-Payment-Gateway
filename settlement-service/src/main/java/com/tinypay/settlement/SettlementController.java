package com.tinypay.settlement;

import com.tinypay.common.Headers;
import com.tinypay.common.web.ApiException;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.batch.core.JobExecutionException;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.format.annotation.DateTimeFormat.ISO;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class SettlementController {

    private final SettlementRepository settlements;
    private final SettlementJob.Runner job;
    private final ReconService recon;

    public SettlementController(SettlementRepository settlements, SettlementJob.Runner job, ReconService recon) {
        this.settlements = settlements;
        this.job = job;
        this.recon = recon;
    }

    public record Detail(Settlement settlement, List<Settlement.Item> items) {}

    @GetMapping({"/v1/settlements", "/dashboard/settlements"})
    List<Settlement> list(@RequestHeader(Headers.MERCHANT_ID) UUID merchant,
            @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE) LocalDate to) {
        return settlements.list(merchant, from, to);
    }

    @GetMapping({"/v1/settlements/{id}", "/dashboard/settlements/{id}"})
    Detail get(@RequestHeader(Headers.MERCHANT_ID) UUID merchant, @PathVariable String id) {
        Settlement s = settlements.find(merchant, id);
        if (s == null) {
            throw ApiException.notFound("settlement");
        }
        return new Detail(s, settlements.items(id));
    }

    @PostMapping("/admin/settlements/run")
    Map<String, String> settle(@RequestParam @DateTimeFormat(iso = ISO.DATE) LocalDate date)
            throws JobExecutionException {
        return Map.of("status", job.run(date));
    }

    @PostMapping("/admin/recon/run")
    ReconService.Report reconcile(@RequestParam @DateTimeFormat(iso = ISO.DATE) LocalDate date) {
        return recon.run(date);
    }

    @GetMapping("/admin/recon")
    List<ReconService.Run> runs() {
        return recon.runs();
    }

    @GetMapping("/admin/recon/{date}")
    ReconService.Report report(@PathVariable @DateTimeFormat(iso = ISO.DATE) LocalDate date) {
        return recon.latest(date);
    }

    @GetMapping(value = "/admin/recon/{date}/csv", produces = "text/csv")
    String csv(@PathVariable @DateTimeFormat(iso = ISO.DATE) LocalDate date) {
        return recon.latest(date).exceptions().stream()
                .map(i -> Stream.of(i.category(), i.type(), i.reference(), i.ourAmount(), i.bankAmount(),
                        i.ourStatus(), i.bankStatus(), i.resolved())
                        .map(v -> Objects.toString(v, "")).collect(Collectors.joining(",")))
                .collect(Collectors.joining("\n",
                        "category,type,reference,our_amount,bank_amount,our_status,bank_status,resolved\n", "\n"));
    }
}

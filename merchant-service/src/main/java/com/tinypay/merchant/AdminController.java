package com.tinypay.merchant;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** The gateway lets only the ADMIN role reach /admin paths. */
@RestController
@RequestMapping("/admin")
public class AdminController {

    private final MerchantService merchants;

    public AdminController(MerchantService merchants) {
        this.merchants = merchants;
    }

    public record Update(@Pattern(regexp = "PENDING|APPROVED|REJECTED") String kycStatus, UUID pricingPlanId,
                         @Positive Long maxTxnPaise) {}

    @GetMapping("/merchants")
    List<MerchantService.Profile> merchants() {
        return merchants.all();
    }

    @PutMapping("/merchants/{id}")
    MerchantService.Profile update(@PathVariable UUID id, @Valid @RequestBody Update body) {
        return merchants.adminUpdate(id, body.kycStatus(), body.pricingPlanId(), body.maxTxnPaise());
    }

    @GetMapping("/pricing-plans")
    List<MerchantService.Plan> plans() {
        return merchants.plans();
    }
}

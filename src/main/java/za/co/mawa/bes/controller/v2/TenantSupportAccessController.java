package za.co.mawa.bes.controller.v2;

import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import za.co.mawa.bes.service.TenantSupportAccessService;
import java.util.Map;

/** MWE-292: authenticated tenant owner consent; never accessible from platform sessions. */
@RestController
@CrossOrigin
@RequiredArgsConstructor
@RequestMapping("/v2/tenant-support-access")
public class TenantSupportAccessController {
    private final TenantSupportAccessService support;

    @GetMapping
    public ResponseEntity<?> status() { return safely(support::status); }

    @PostMapping("/otp")
    public ResponseEntity<?> otp() { return safely(support::issueOtp); }

    @PostMapping("/window")
    public ResponseEntity<?> window(@RequestBody Map<String, Object> request) {
        return safely(() -> support.openWindow(Integer.parseInt(String.valueOf(request.get("minutes")))));
    }

    @PostMapping("/close")
    public ResponseEntity<?> close() { return safely(support::close); }

    private ResponseEntity<?> safely(java.util.function.Supplier<Map<String, Object>> action) {
        try { return ResponseEntity.ok(action.get()); }
        catch (SecurityException ex) { return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("message", ex.getMessage())); }
        catch (IllegalArgumentException ex) { return ResponseEntity.badRequest().body(Map.of("message", ex.getMessage())); }
    }
}

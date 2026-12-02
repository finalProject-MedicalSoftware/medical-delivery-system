package id.nevo.monitoring;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** OPERATOR-only status; registered even while HMI integration routes are off. */
@RestController
@RequestMapping("/api/v1/hmi/admin")
public class HmiAvailabilityApi {
    private final boolean integrationEnabled;
    private final boolean clinicalEnabled;

    public HmiAvailabilityApi(@Value("${nevo.hmi.integration-enabled:false}") boolean integrationEnabled,
                              @Value("${nevo.hmi.clinical-enabled:false}") boolean clinicalEnabled) {
        this.integrationEnabled = integrationEnabled;
        this.clinicalEnabled = clinicalEnabled;
    }

    @GetMapping("/availability")
    public Map<String, Boolean> availability() {
        return Map.of("integrationEnabled", integrationEnabled, "clinicalEnabled", clinicalEnabled);
    }
}

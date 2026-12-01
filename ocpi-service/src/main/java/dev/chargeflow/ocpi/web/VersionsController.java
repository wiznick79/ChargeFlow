package dev.chargeflow.ocpi.web;

import dev.chargeflow.ocpi.model.OcpiResponse;
import dev.chargeflow.ocpi.model.Version;
import dev.chargeflow.ocpi.model.VersionDetails;
import dev.chargeflow.ocpi.model.VersionDetails.Endpoint;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** Version discovery: the one version offered and the modules it has. Behind the token like the rest. */
@RestController
public class VersionsController {

    public static final String VERSION = "2.2.1";

    private final OcpiUrls urls;

    public VersionsController(OcpiUrls urls) {
        this.urls = urls;
    }

    @GetMapping("/ocpi/versions")
    public OcpiResponse<List<Version>> versions() {
        return OcpiResponse.success(List.of(new Version(VERSION, urls.base() + "/ocpi/" + VERSION)));
    }

    @GetMapping("/ocpi/" + VERSION)
    public OcpiResponse<VersionDetails> details() {
        String cpo = urls.base() + "/ocpi/cpo/" + VERSION;
        return OcpiResponse.success(new VersionDetails(VERSION, List.of(
                new Endpoint("cdrs", "SENDER", cpo + "/cdrs"),
                new Endpoint("locations", "SENDER", cpo + "/locations"))));
    }
}

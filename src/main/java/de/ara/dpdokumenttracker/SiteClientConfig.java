package de.ara.dpdokumenttracker;

import java.net.URI;
import java.util.Properties;
import java.util.function.Consumer;

record SiteClientConfig(String mode, String url, DaysStrategy daysStrategy) {
    static SiteClientConfig load(Properties properties) {
        String mode = properties.getProperty("dp.site.client", "http");
        if (!mode.equals("http") && !mode.equals("playwright")) {
            throw new IllegalArgumentException("dp.site.client must be http or playwright");
        }
        String url = properties.getProperty("dp.site.url", HttpAppointmentSiteClient.DEFAULT_URL);
        DaysStrategy strategy = DaysStrategy.from(properties);
        try {
            URI uri = URI.create(url);
            if (uri.getHost() != null && ("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))) {
                return new SiteClientConfig(mode, url, strategy);
            }
        } catch (IllegalArgumentException invalid) {
            // Avoid exposing URL parameters in configuration errors.
        }
        throw new IllegalArgumentException("dp.site.url must be an absolute HTTP(S) URL");
    }

    void withClient(Consumer<AppointmentSiteClient> run) {
        if (mode.equals("http")) {
            run.accept(new HttpAppointmentSiteClient(url));
        } else {
            try (var client = new ManagedPlaywrightClient(url, ChromiumSession::new, java.time.Instant::now, daysStrategy)) {
                run.accept(client);
            }
        }
    }
}

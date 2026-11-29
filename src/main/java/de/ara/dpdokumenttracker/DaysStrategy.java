package de.ara.dpdokumenttracker;

import java.util.Properties;

enum DaysStrategy {
    FETCH, UI;

    static DaysStrategy from(Properties properties) {
        return switch (properties.getProperty("dp.browser.daysStrategy", "fetch")) {
            case "fetch" -> FETCH;
            case "ui" -> UI;
            default -> throw new IllegalArgumentException("dp.browser.daysStrategy must be fetch or ui");
        };
    }
}

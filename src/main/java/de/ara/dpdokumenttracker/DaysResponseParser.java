package de.ara.dpdokumenttracker;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import com.google.gson.Strictness;

final class DaysResponseParser {
    private static final Gson JSON = new GsonBuilder().setStrictness(Strictness.STRICT).create();
    private DaysResponseParser() {}

    static AvailabilityResult parseJson(String text, String html) {
        try {
            return parse(JSON.fromJson(text, Object.class), html);
        } catch (JsonParseException invalidJson) {
            return new AvailabilityResult(AppointmentStatus.ERROR, List.of(), html);
        }
    }

    static AvailabilityResult parse(Object payload, String html) {
        if (!(payload instanceof Map<?, ?> object) || !(object.get("days") instanceof List<?> days)) {
            TrackerLogger.getLogger().warning("Days POST returned invalid JSON or missing days array");
            return new AvailabilityResult(AppointmentStatus.ERROR, List.of(), html);
        }
        List<String> dates = new ArrayList<>();
        for (Object item : days) {
            if (!(item instanceof Map<?, ?> day) || !(day.get("date") instanceof String date)
                    || !date.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
                return new AvailabilityResult(AppointmentStatus.ERROR, List.of(), html);
            }
            try {
                LocalDate.parse(date);
            } catch (DateTimeParseException e) {
                return new AvailabilityResult(AppointmentStatus.ERROR, List.of(), html);
            }
            if (Boolean.TRUE.equals(day.get("isAllowed"))) {
                dates.add(date);
            }
        }
        return new AvailabilityResult(dates.isEmpty() ? AppointmentStatus.FULLY_BOOKED
                : AppointmentStatus.AVAILABLE, dates, html);
    }
}

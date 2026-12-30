package Ellithium.Utilities.ai;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

/**
 * The Tier-3 decision answer as a Gemini response schema: decision (SELECT / ABSTAIN), candidateIndex (null for ABSTAIN),
 * bestCandidateIndex (the most likely shortlisted candidate, also on ABSTAIN), confidence in [0, 1] and reason; every field is required.
 */
final class Tier3DecisionSchema {
    private Tier3DecisionSchema() {}

    /** Gemini {@code responseSchema} (OpenAPI subset: upper-case types, {@code nullable}). */
    static JsonObject gemini() {
        JsonObject props = new JsonObject();
        props.add("decision", enumString("STRING"));
        JsonObject idx = new JsonObject();
        idx.addProperty("type", "INTEGER");
        idx.addProperty("nullable", true);
        props.add("candidateIndex", idx);
        JsonObject best = new JsonObject(); best.addProperty("type", "INTEGER"); props.add("bestCandidateIndex", best);
        JsonObject conf = new JsonObject(); conf.addProperty("type", "NUMBER"); props.add("confidence", conf);
        JsonObject reason = new JsonObject(); reason.addProperty("type", "STRING"); props.add("reason", reason);
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "OBJECT");
        schema.add("properties", props);
        schema.add("required", required());
        return schema;
    }

    private static JsonObject enumString(String type) {
        JsonObject d = new JsonObject();
        d.addProperty("type", type);
        JsonArray en = new JsonArray(); en.add("SELECT"); en.add("ABSTAIN");
        d.add("enum", en);
        return d;
    }

    private static JsonArray required() {
        JsonArray req = new JsonArray();
        req.add("decision"); req.add("candidateIndex");
        req.add("bestCandidateIndex"); req.add("confidence");
        req.add("reason");
        return req;
    }
}

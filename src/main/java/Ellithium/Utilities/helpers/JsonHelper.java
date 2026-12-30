package Ellithium.Utilities.helpers;

import Ellithium.core.logging.LogLevel;
import static Ellithium.core.reporting.Reporter.log;
import Ellithium.core.reporting.Reporter;
import com.google.gson.*;
import com.google.gson.reflect.TypeToken;
import java.io.*;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.*;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonPrimitive;
import java.util.concurrent.ConcurrentHashMap;

public class JsonHelper {

    // In-memory lock registry for file paths
    private static final ConcurrentHashMap<String, Object> fileLocks = new ConcurrentHashMap<>();
    private static Object getFileLock(String filePath) {
        return fileLocks.computeIfAbsent(filePath, k -> new Object());
    }

    /**
     * Reads JSON data and returns it as a list of maps.
     * @param filePath Path to the JSON file.
     * @return List of maps representing the JSON data.
     */
    public static List<Map<String, String>> getJsonData(String filePath) {
        List<Map<String, String>> data = new ArrayList<>();
        File jsonFile = new File(filePath);

        if (!jsonFile.exists()) {
            log("JSON file does not exist: ", LogLevel.ERROR, filePath);
            throw new FileHelperException("JSON file does not exist: " + filePath);
        }

        log("Attempting to read JSON data from file: ", LogLevel.INFO_BLUE, filePath);

        synchronized (getFileLock(filePath)) {
            try (FileReader reader = new FileReader(jsonFile, StandardCharsets.UTF_8)) {
                JsonElement jsonElement = JsonParser.parseReader(reader);

                if (jsonElement.isJsonArray()) {
                    // Handle JSON array
                    JsonArray jsonArray = jsonElement.getAsJsonArray();
                    for (JsonElement element : jsonArray) {
                        if (element.isJsonObject()) {
                            data.add(convertJsonObjectToMap(element.getAsJsonObject()));
                        }
                    }
                } else if (jsonElement.isJsonObject()) {
                    // Handle single JSON object
                    data.add(convertJsonObjectToMap(jsonElement.getAsJsonObject()));
                } else {
                    Reporter.log("JSON data in file is neither an array nor an object", LogLevel.ERROR, filePath);
                }

                log("Successfully read JSON file: ", LogLevel.INFO_GREEN, filePath);
            } catch (IOException | JsonSyntaxException e) {
                log("Failed to read JSON file: ", LogLevel.ERROR, filePath);
                Reporter.log("Root Cause: ", LogLevel.ERROR, e.getMessage());
                throw FileHelperException.of("Failed to read JSON file: " + filePath, e);
            }
        }
        return data;
    }

    public static List<Map<String, String>> getJsonData(java.nio.file.Path path) {
        return getJsonData(path != null ? path.toString() : null);
    }

    public static void setJsonData(java.nio.file.Path path, List<Map<String, String>> data) {
        setJsonData(path != null ? path.toString() : null, data);
    }

    public static String getJsonKeyValue(java.nio.file.Path path, String key) {
        return getJsonKeyValue(path != null ? path.toString() : null, key);
    }

    public static void setJsonKeyValue(java.nio.file.Path path, String key, String value) {
        setJsonKeyValue(path != null ? path.toString() : null, key, value);
    }

    /**
     * Converts a JsonObject to a Map.
     * @param jsonObject The JsonObject to convert.
     * @return Map with string key-value pairs.
     */
    private static Map<String, String> convertJsonObjectToMap(JsonObject jsonObject) {
        Map<String, String> recordMap = new HashMap<>();
        for (Map.Entry<String, JsonElement> entry : jsonObject.entrySet()) {
            JsonElement value = entry.getValue();
            if (value.isJsonPrimitive()) {
                recordMap.put(entry.getKey(), value.getAsString());
            } else {
                recordMap.put(entry.getKey(), value.toString());
            }
        }
        return recordMap;
    }

    /**
     * Writes a list of maps as JSON data to a file.
     * Modified to append new data if file already has data.
     * @param filePath Path to the target JSON file.
     * @param data List of maps containing the data.
     */
    public static void setJsonData(String filePath, List<Map<String, String>> data) {
        log("Attempting to write JSON data to file: ", LogLevel.INFO_BLUE, filePath);
        File jsonFile = new File(filePath);
        
        synchronized (getFileLock(filePath)) {
            if (!jsonFile.exists()) {
                try {
                    if (jsonFile.getParentFile() != null && !jsonFile.getParentFile().exists()) {
                        jsonFile.getParentFile().mkdirs();
                    }
                    if (jsonFile.createNewFile()) {
                        log("Created new JSON file: ", LogLevel.INFO_GREEN, filePath);
                    }
                } catch (IOException e) {
                    log("Failed to create JSON file: ", LogLevel.ERROR, filePath);
                    Reporter.log("Root Cause: ", LogLevel.ERROR, e.getCause() != null ? e.getCause().toString() : e.toString());
                    throw FileHelperException.of("Failed to create JSON file: " + filePath, e);
                }
            }

            // Read existing content, ensuring it's a JSON array; otherwise, initialize a new array.
            JsonArray jsonArray = new JsonArray();
            try (FileReader reader = new FileReader(jsonFile, StandardCharsets.UTF_8)) {
                JsonElement existingElement = JsonParser.parseReader(reader);
                if (existingElement != null && existingElement.isJsonArray()) {
                    jsonArray = existingElement.getAsJsonArray();
                }
            } catch (Exception ex) {
                // ...ignore errors and use new jsonArray...
            }

            // Append new data to existing array.
            for (Map<String, String> record : data) {
                JsonObject jsonObject = new JsonObject();
                for (Map.Entry<String, String> entry : record.entrySet()) {
                    jsonObject.add(entry.getKey(), new JsonPrimitive(entry.getValue()));
                }
                jsonArray.add(jsonObject);
            }

            try (FileWriter writer = new FileWriter(jsonFile, StandardCharsets.UTF_8)) {
                writer.write(new GsonBuilder().setPrettyPrinting().create().toJson(jsonArray));
                log("Successfully wrote data to JSON file: ", LogLevel.INFO_GREEN, filePath);
            } catch (IOException e) {
                log("Failed to write JSON file: ", LogLevel.ERROR, filePath);
                Reporter.log("Root Cause: ", LogLevel.ERROR, e.getCause() != null ? e.getCause().toString() : e.toString());
                throw FileHelperException.of("Failed to write JSON file: " + filePath, e);
            }
        }
    }

    /**
     * Retrieves the value for a specific key from a JSON file.
     * @param filePath Path to the JSON file.
     * @param key The key to look for.
     * @return The value corresponding to the key.
     */
    public static String getJsonKeyValue(String filePath, String key) {
        File jsonFile = new File(filePath );
        if (!jsonFile.exists()) {
            log("JSON file does not exist: ", LogLevel.ERROR, filePath);
            throw new FileHelperException("JSON file does not exist: " + filePath);
        }
        log("Reading value for key: " + key + " from JSON file: ", LogLevel.INFO_BLUE, filePath);
        synchronized (getFileLock(filePath)) {
            try (FileReader reader = new FileReader(jsonFile, StandardCharsets.UTF_8)) {
                JsonElement parsed = JsonParser.parseReader(reader);
                if (!parsed.isJsonObject()) {
                    log("JSON file is not a top-level object: ", LogLevel.ERROR, filePath);
                    return null;
                }
                JsonObject jsonObject = parsed.getAsJsonObject();
                log("Successfully read value for key: " + key + " from JSON file: ", LogLevel.INFO_GREEN, filePath);
                var value = jsonObject.get(key);
                if (value != null && !value.isJsonNull()) {
                    return value.getAsString();
                } else {
                    return null;
                }
            } catch (FileNotFoundException e) {
                log("Failed to find JSON file: ", LogLevel.ERROR, filePath);
                Reporter.log("Root Cause: ",LogLevel.ERROR,e.getCause() != null ? e.getCause().toString() : e.toString());
                throw FileHelperException.of("Failed to find JSON file: " + filePath, e);
            } catch (IOException | JsonSyntaxException e) {
                log("Failed to read JSON file: ", LogLevel.ERROR, filePath);
                Reporter.log("Root Cause: ",LogLevel.ERROR,e.getCause() != null ? e.getCause().toString() : e.toString());
                throw FileHelperException.of("Failed to read JSON file: " + filePath, e);
            }
        }
    }

    /**
     * Sets or updates a specific key-value pair in a JSON file.
     * @param filePath Path to the JSON file.
     * @param key The key to set.
     * @param value The value to set.
     */
    public static void setJsonKeyValue(String filePath, String key, String value) {
        File jsonFile = new File(filePath);

        synchronized (getFileLock(filePath)) {
            if (!jsonFile.exists()) {
                try {
                    if (jsonFile.getParentFile() != null && !jsonFile.getParentFile().exists()) {
                        jsonFile.getParentFile().mkdirs();
                    }
                    if (jsonFile.createNewFile()) {
                        log("Created new JSON file: ", LogLevel.INFO_GREEN, filePath);
                    }
                } catch (IOException e) {
                    log("Failed to create JSON file: ", LogLevel.ERROR, filePath);
                    Reporter.log("Root Cause: ",LogLevel.ERROR,e.getCause() != null ? e.getCause().toString() : e.toString());
                    throw FileHelperException.of("Failed to create JSON file: " + filePath, e);
                }
            }
            log("Setting value for key: " + key + " in JSON file: ", LogLevel.INFO_BLUE, filePath);
            try (FileReader reader = new FileReader(jsonFile, StandardCharsets.UTF_8)) {
                JsonElement jsonElement;
                try {
                    jsonElement = JsonParser.parseReader(reader);
                } catch (JsonParseException e) {
                    log("JSON file content is malformed — overwriting with a fresh object: ", LogLevel.ERROR, filePath);
                    jsonElement = null;
                }

                // Initialize as empty object if file is empty, malformed, or not a JSON object
                if (jsonElement == null || !jsonElement.isJsonObject()) {
                    jsonElement = new JsonObject();
                }
                JsonObject jsonObj = jsonElement.getAsJsonObject();

                jsonObj.addProperty(key, value);

                try (FileWriter writer = new FileWriter(jsonFile, StandardCharsets.UTF_8)) {
                    writer.write(new GsonBuilder().setPrettyPrinting().create().toJson(jsonObj));
                    log("Successfully updated JSON file: ", LogLevel.INFO_GREEN, filePath);
                }

            } catch (IOException e) {
                log("Failed to update JSON file: ", LogLevel.ERROR, filePath);
                Reporter.log("Root Cause: ",LogLevel.ERROR,e.getCause() != null ? e.getCause().toString() : e.toString());
                throw FileHelperException.of("Failed to update JSON file: " + filePath, e);
            }
        }
    }

    /**
     * Removes a top-level key from a JSON file and keeps all others.
     * @param filePath Path to the JSON file.
     * @param key The key to remove.
     */
    public static void removeJsonKey(String filePath, String key) {
        log("Removing key: " + key + " from JSON file: ", LogLevel.INFO_BLUE, filePath);
        modifyJsonStructure(filePath, jsonObject -> jsonObject.remove(key) != null);
    }

    /**
     * Validates that a JSON file contains all required keys.
     * @param filePath Path to the JSON file.
     * @param requiredKeys List of required keys.
     * @return true if all keys are present, false otherwise.
     */
    public static boolean validateJsonKeys(String filePath, List<String> requiredKeys) {
        log("Validating keys in JSON file: ", LogLevel.INFO_BLUE, filePath);
        File jsonFile = new File(filePath);

        if (!jsonFile.exists()) {
            log("JSON file does not exist: ", LogLevel.ERROR, filePath);
            return false;
        }

        synchronized (getFileLock(filePath)) {
            try (FileReader reader = new FileReader(jsonFile, StandardCharsets.UTF_8)) {
                JsonElement parsed = JsonParser.parseReader(reader);
                if (!parsed.isJsonObject()) {
                    log("JSON file is not a top-level object: ", LogLevel.ERROR, filePath);
                    return false;
                }
                JsonObject jsonObject = parsed.getAsJsonObject();

                for (String key : requiredKeys) {
                    if (!jsonObject.has(key)) {
                        log("Missing key in JSON file: " + key, LogLevel.ERROR);
                        return false;
                    }
                }
                log("All required keys are present in JSON file: ", LogLevel.INFO_GREEN, filePath);
                return true;

            } catch (IOException e) {
                log("Failed to validate keys in JSON file: ", LogLevel.ERROR, filePath);
                Reporter.log("Root Cause: ", LogLevel.ERROR, e.getCause() != null ? e.getCause().toString() : e.getMessage());
            }
            return false;
        }
    }

    public static boolean validateJsonKeys(java.nio.file.Path path, List<String> requiredKeys) {
        return validateJsonKeys(path != null ? path.toString() : null, requiredKeys);
    }

    /**
     * Reads nested JSON data and returns it as a map.
     * @param filePath Path to the JSON file.
     * @return Map containing the nested JSON data.
     */
    public static Map<String, Object> getNestedJsonData(String filePath) {
        File jsonFile = new File(filePath );
        if (!jsonFile.exists()) {
            log("JSON file does not exist: ", LogLevel.ERROR, filePath);
            throw new FileHelperException("JSON file does not exist: " + filePath);
        }

        log("Attempting to read nested JSON data from file: ", LogLevel.INFO_BLUE, filePath);

        synchronized (getFileLock(filePath)) {
            try (FileReader reader = new FileReader(jsonFile, StandardCharsets.UTF_8)) {
                JsonElement parsed = JsonParser.parseReader(reader);
                if (!parsed.isJsonObject()) {
                    log("JSON file is not a top-level object: ", LogLevel.ERROR, filePath);
                    return Collections.emptyMap();
                }
                return parseJsonObject(parsed.getAsJsonObject());

            } catch (FileNotFoundException e) {
                log("Failed to find JSON file: ", LogLevel.ERROR, filePath);
                Reporter.log("Root Cause: ", LogLevel.ERROR, e.getCause() != null ? e.getCause().toString() : e.getMessage());
                throw FileHelperException.of("Failed to find JSON file: " + filePath, e);
            } catch (IOException | JsonSyntaxException e) {
                log("Failed to read JSON file: ", LogLevel.ERROR, filePath);
                Reporter.log("Root Cause: ", LogLevel.ERROR, e.getCause() != null ? e.getCause().toString() : e.getMessage());
                throw FileHelperException.of("Failed to read JSON file: " + filePath, e);
            }
        }
    }

    /**
     * Recursively parses a JsonObject into a Map.
     * @param jsonObject The JsonObject to parse.
     * @return Map representing the JSON structure.
     */
    private static Map<String, Object> parseJsonObject(JsonObject jsonObject) {
        Map<String, Object> map = new HashMap<>();
        for (Map.Entry<String, JsonElement> entry : jsonObject.entrySet()) {
            JsonElement value = entry.getValue();
            if (value.isJsonObject()) {
                map.put(entry.getKey(), parseJsonObject(value.getAsJsonObject()));
            } else if (value.isJsonArray()) {
                map.put(entry.getKey(), parseJsonArray(value.getAsJsonArray()));
            } else {
                map.put(entry.getKey(), value.getAsString());
            }
        }
        return map;
    }

    /**
     * Recursively parses a JsonArray into a List.
     * @param jsonArray The JsonArray to parse.
     * @return List representing the JSON array.
     */
    private static List<Object> parseJsonArray(JsonArray jsonArray) {
        List<Object> list = new ArrayList<>();
        for (JsonElement element : jsonArray) {
            if (element.isJsonObject()) {
                list.add(parseJsonObject(element.getAsJsonObject()));
            } else if (element.isJsonArray()) {
                list.add(parseJsonArray(element.getAsJsonArray()));
            } else {
                list.add(element.getAsString());
            }
        }
        return list;
    }

    /**
     * Compares two JSON files for equality.
     * @param filePath1 Path to the first JSON file.
     * @param filePath2 Path to the second JSON file.
     * @return true if the files are equal, false otherwise.
     */
    public static boolean compareJsonFiles(String filePath1, String filePath2) {
        File file1 = new File(filePath1 );
        File file2 = new File(filePath2 );

        if (!file1.exists() || !file2.exists()) {
            log("One or both JSON files do not exist.", LogLevel.ERROR, filePath1 + ", " + filePath2);
            throw new FileHelperException("One or both JSON files do not exist: " + filePath1 + ", " + filePath2);
        }

        log("Comparing JSON files: ", LogLevel.INFO_BLUE, filePath1 + " and " + filePath2);

        return withFileLocks(() -> {
            try (FileReader reader1 = new FileReader(file1, StandardCharsets.UTF_8); FileReader reader2 = new FileReader(file2, StandardCharsets.UTF_8)) {
                JsonElement json1 = JsonParser.parseReader(reader1);
                JsonElement json2 = JsonParser.parseReader(reader2);
                boolean isEqual = json1.equals(json2);
                log("Comparison result: " + isEqual, isEqual ? LogLevel.INFO_GREEN : LogLevel.ERROR, null);
                return isEqual;

            } catch (IOException | JsonSyntaxException e) {
                log("Failed to compare JSON files.", LogLevel.ERROR, filePath1 + ", " + filePath2);
                Reporter.log("Root Cause: ", LogLevel.ERROR, e.getCause() != null ? e.getCause().toString() : e.getMessage());
                throw FileHelperException.of("Failed to compare JSON files: " + filePath1 + ", " + filePath2, e);
            }
        }, filePath1, filePath2);
    }

    public static boolean compareJsonFiles(java.nio.file.Path path1, java.nio.file.Path path2) {
        return compareJsonFiles(path1 != null ? path1.toString() : null, path2 != null ? path2.toString() : null);
    }

    /**
     * Runs {@code action} while holding the locks for every given path, always acquired in
     * ascending path order, so two threads locking the same set of files (in any argument order)
     * can never deadlock.
     */
    private static <T> T withFileLocks(java.util.function.Supplier<T> action, String... paths) {
        String[] sorted = paths.clone();
        java.util.Arrays.sort(sorted);
        return withFileLocksSorted(action, sorted, 0);
    }

    private static <T> T withFileLocksSorted(java.util.function.Supplier<T> action, String[] sortedPaths, int i) {
        if (i >= sortedPaths.length) return action.get();
        synchronized (getFileLock(sortedPaths[i])) {
            return withFileLocksSorted(action, sortedPaths, i + 1);
        }
    }

    /**
     * Merges JSON data from two files and writes the merged data to a new file.
     * @param sourceFilePath1 Path to the first JSON file.
     * @param sourceFilePath2 Path to the second JSON file.
     * @param targetFilePath Path for the merged output file.
     */
    public static void mergeJsonFiles(String sourceFilePath1, String sourceFilePath2, String targetFilePath) {
        File file1 = new File(sourceFilePath1 );
        File file2 = new File(sourceFilePath2 );
        File targetFile = new File(targetFilePath);

        if (!file1.exists() || !file2.exists()) {
            log("One or both source JSON files do not exist.", LogLevel.ERROR, sourceFilePath1 + ", " + sourceFilePath2);
            throw new FileHelperException("One or both source JSON files do not exist: " + sourceFilePath1 + ", " + sourceFilePath2);
        }

        log("Merging JSON files: ", LogLevel.INFO_BLUE, sourceFilePath1 + " and " + sourceFilePath2);

        withFileLocks(() -> {
            try (FileReader reader1 = new FileReader(file1, StandardCharsets.UTF_8); FileReader reader2 = new FileReader(file2, StandardCharsets.UTF_8)) {
                JsonElement parsed1 = JsonParser.parseReader(reader1);
                JsonElement parsed2 = JsonParser.parseReader(reader2);
                if (!parsed1.isJsonObject() || !parsed2.isJsonObject()) {
                    log("One or both JSON files are not top-level objects — merge requires objects.", LogLevel.ERROR, sourceFilePath1 + ", " + sourceFilePath2);
                    return null;
                }
                JsonObject json1 = parsed1.getAsJsonObject();
                JsonObject json2 = parsed2.getAsJsonObject();

                for (Map.Entry<String, JsonElement> entry : json2.entrySet()) {
                    json1.add(entry.getKey(), entry.getValue());
                }

                if (targetFile.getParentFile() != null && !targetFile.getParentFile().exists()) {
                    targetFile.getParentFile().mkdirs();
                }
                try (FileWriter writer = new FileWriter(targetFile, StandardCharsets.UTF_8)) {
                    writer.write(new GsonBuilder().setPrettyPrinting().create().toJson(json1));
                    log("Successfully merged JSON files to: ", LogLevel.INFO_GREEN, targetFilePath);
                }

            } catch (IOException | JsonSyntaxException e) {
                log("Failed to merge JSON files.", LogLevel.ERROR, sourceFilePath1 + ", " + sourceFilePath2);
                Reporter.log("Root Cause: ", LogLevel.ERROR, e.getCause() != null ? e.getCause().toString() : e.getMessage());
                throw FileHelperException.of("Failed to merge JSON files: " + sourceFilePath1 + ", " + sourceFilePath2, e);
            }
            return null;
        }, sourceFilePath1, sourceFilePath2, targetFilePath);
    }

    /**
     * Updates a nested JSON key with a new value.
     * @param filePath Path to the JSON file.
     * @param keys List of keys representing the nested path.
     * @param newValue New value to set.
     */
    public static void updateNestedJsonKey(String filePath, List<String> keys, String newValue) {
        File jsonFile = new File(filePath );
        if (!jsonFile.exists()) {
            log("JSON file does not exist: ", LogLevel.ERROR, filePath);
            throw new FileHelperException("JSON file does not exist: " + filePath);
        }

        log("Updating nested JSON key in file: ", LogLevel.INFO_BLUE, filePath);

        try (FileReader reader = new FileReader(jsonFile, StandardCharsets.UTF_8)) {
            JsonObject jsonObject = JsonParser.parseReader(reader).getAsJsonObject();
            JsonObject current = jsonObject;

            for (int i = 0; i < keys.size() - 1; i++) {
                String key = keys.get(i);
                if (current.has(key) && current.get(key).isJsonObject()) {
                    current = current.getAsJsonObject(key);
                } else {
                    log("Key not found or invalid structure: " + key, LogLevel.ERROR, filePath);
                    return;
                }
            }

            String finalKey = keys.getLast();
            current.addProperty(finalKey, newValue);

            try (FileWriter writer = new FileWriter(jsonFile, StandardCharsets.UTF_8)) {
                writer.write(new GsonBuilder().setPrettyPrinting().create().toJson(jsonObject));
                log("Successfully updated nested key in JSON file: ", LogLevel.INFO_GREEN, filePath);
            }

        } catch (IOException | JsonSyntaxException e) {
            log("Failed to update nested JSON key.", LogLevel.ERROR, filePath);
            Reporter.log("Root Cause: ", LogLevel.ERROR, e.getCause() != null ? e.getCause().toString() : e.getMessage());
            throw FileHelperException.of("Failed to update nested JSON key: " + filePath, e);
        }
    }

    /**
     * Appends a value to a JSON array at a given path.
     * @param filePath Path to the JSON file.
     * @param arrayPath List representing the path to the array.
     * @param value Value to append.
     */
    public static void appendToJsonArray(String filePath, List<String> arrayPath, String value) {
        log("Appending to JSON array at path: " + String.join(".", arrayPath), LogLevel.INFO_BLUE, filePath);
        modifyJsonStructure(filePath, (jsonObject) -> {
            JsonArray targetArray = navigateToArray(jsonObject, arrayPath);
            if(targetArray != null) {
                targetArray.add(value);
                return true;
            }
            return false;
        });
    }

    /**
     * Inserts a value into a JSON array at a specified index.
     * @param filePath Path to the JSON file.
     * @param arrayPath List representing the path to the array.
     * @param index The index at which to insert.
     * @param value Value to insert.
     */
    public static void insertIntoJsonArray(String filePath, List<String> arrayPath, int index, String value) {
        log("Inserting into JSON array at path: " + String.join(".", arrayPath), LogLevel.INFO_BLUE, filePath);
        modifyJsonStructure(filePath, (jsonObject) -> {
            JsonArray targetArray = navigateToArray(jsonObject, arrayPath);
            if (targetArray != null && index >= 0 && index <= targetArray.size()) {
                JsonArray newArray = new JsonArray();
                for (int i = 0; i < targetArray.size(); i++) {
                    if (i == index) {
                        newArray.add(new JsonPrimitive(value));
                    }
                    newArray.add(targetArray.get(i));
                }
                if (index == targetArray.size()) {
                    newArray.add(new JsonPrimitive(value));
                }
                JsonObject parent = jsonObject;
                for (int i = 0; i < arrayPath.size() - 1; i++) {
                    parent = parent.getAsJsonObject(arrayPath.get(i));
                }
                parent.add(arrayPath.getLast(), newArray);
                return true;
            }
            return false;
        });
    }

    /**
     * Removes a value from a JSON array at a specified index.
     * @param filePath Path to the JSON file.
     * @param arrayPath List representing the path to the array.
     * @param index Index of the element to remove.
     */
    public static void removeFromJsonArray(String filePath, List<String> arrayPath, int index) {
        log("Removing from JSON array at path: " + String.join(".", arrayPath), LogLevel.INFO_BLUE, filePath);
        modifyJsonStructure(filePath, (jsonObject) -> {
            JsonArray targetArray = navigateToArray(jsonObject, arrayPath);
            if(targetArray != null && index >= 0 && index < targetArray.size()) {
                targetArray.remove(index);
                return true;
            }
            return false;
        });
    }

    /**
     * Retrieves a value from a nested JSON structure based on a path.
     * @param filePath Path to the JSON file.
     * @param pathKeys List of keys representing the nested path.
     * @return The value at the nested path.
     */
    public static String getValueFromNestedPath(String filePath, List<String> pathKeys) {
        log("Reading from nested path: " + String.join(".", pathKeys), LogLevel.INFO_BLUE, filePath);
        File jsonFile = new File(filePath);

        if (!jsonFile.exists()) {
            log("JSON file does not exist: ", LogLevel.ERROR, filePath);
            throw new FileHelperException("JSON file does not exist: " + filePath);
        }

        synchronized (getFileLock(filePath)) {
            try (FileReader reader = new FileReader(jsonFile, StandardCharsets.UTF_8)) {
                JsonElement currentElement = JsonParser.parseReader(reader);

                for(String key : pathKeys) {
                    if(currentElement.isJsonObject()) {
                        JsonObject obj = currentElement.getAsJsonObject();
                        currentElement = obj.has(key) ? obj.get(key) : null;
                    } else if(currentElement.isJsonArray()) {
                        try {
                            int index = Integer.parseInt(key);
                            JsonArray array = currentElement.getAsJsonArray();
                            currentElement = index >= 0 && index < array.size() ? array.get(index) : null;
                        } catch (NumberFormatException e) {
                            return null;
                        }
                    } else {
                        currentElement = null; // a plain value has nothing below it
                    }
                    if(currentElement == null) break;
                }

                if(currentElement != null && currentElement.isJsonPrimitive()) {
                    log("Successfully read nested value", LogLevel.INFO_GREEN, filePath);
                    return currentElement.getAsString();
                }
                return null;

            } catch (Exception e) {
                log("Failed to read nested path", LogLevel.ERROR, filePath);
                Reporter.log("Root Cause: ", LogLevel.ERROR, e.getCause() != null ? e.getCause().toString() : e.getMessage());
                throw FileHelperException.of("Failed to read nested path: " + filePath, e);
            }
        }
    }

    /**
     * Modifies a value at a nested JSON path.
     * @param filePath Path to the JSON file.
     * @param pathKeys List of keys representing the nested path.
     * @param newValue New value to set.
     */
    public static void modifyInNestedPath(String filePath, List<String> pathKeys, String newValue) {
        log("Modifying nested path: " + String.join(".", pathKeys), LogLevel.INFO_BLUE, filePath);
        modifyJsonStructure(filePath, (jsonObject) -> {
            JsonElement currentElement = jsonObject;
            JsonObject parentObject = null;
            String finalKey = null;

            for(String key : pathKeys) {
                parentObject = currentElement.isJsonObject() ? currentElement.getAsJsonObject() : null;
                if(parentObject == null) return false;

                if(parentObject.has(key)) {
                    currentElement = parentObject.get(key);
                    finalKey = key;
                } else {
                    return false;
                }
            }

            if(parentObject != null && finalKey != null) {
                parentObject.addProperty(finalKey, newValue);
                return true;
            }
            return false;
        });
    }

    // Generic modification helper
    private static void modifyJsonStructure(String filePath, java.util.function.Function<JsonObject, Boolean> modifier) {
        File jsonFile = new File(filePath);

        if (!jsonFile.exists()) {
            log("JSON file does not exist: ", LogLevel.ERROR, filePath);
            throw new FileHelperException("JSON file does not exist: " + filePath);
        }

        synchronized (getFileLock(filePath)) {
            try (FileReader reader = new FileReader(jsonFile, StandardCharsets.UTF_8)) {
                JsonElement parsed = JsonParser.parseReader(reader);
                if (!parsed.isJsonObject()) {
                    log("JSON file is not a top-level object: ", LogLevel.ERROR, filePath);
                    return;
                }
                JsonObject jsonObject = parsed.getAsJsonObject();

                if (modifier.apply(jsonObject)) {
                    try (FileWriter writer = new FileWriter(jsonFile, StandardCharsets.UTF_8)) {
                        writer.write(new GsonBuilder().setPrettyPrinting().create().toJson(jsonObject));
                        log("Successfully modified JSON structure", LogLevel.INFO_GREEN, filePath);
                    }
                } else {
                    log("Failed to locate target structure", LogLevel.ERROR, filePath);
                }

            } catch (Exception e) {
                log("Failed to modify JSON structure", LogLevel.ERROR, filePath);
                Reporter.log("Root Cause: ", LogLevel.ERROR, e.getCause() != null ? e.getCause().toString() : e.getMessage());
                throw FileHelperException.of("Failed to modify JSON structure: " + filePath, e);
            }
        }
    }

    /**
     * Navigates to a JSON array at a specified path.
     * @param root The root JsonObject.
     * @param path List representing the path.
     * @return The JsonArray located at the path.
     */
    private static JsonArray navigateToArray(JsonObject root, List<String> path) {
        JsonElement current = root;
        for(int i = 0; i < path.size(); i++) {
            if(current.isJsonObject()) {
                JsonObject obj = current.getAsJsonObject();
                if(!obj.has(path.get(i))) return null;
                current = obj.get(path.get(i));
            }
            // Handle array indices if needed
            if(i == path.size()-1 && !current.isJsonArray()) return null;
        }
        return current.getAsJsonArray();
    }

    /**
     * Creates a JSON array at a specific path in the JSON structure.
     * @param filePath Path to the JSON file.
     * @param arrayPath List representing the path where the array should be created.
     */
    public static void createArrayAtPath(String filePath, List<String> arrayPath) {
        log("Creating array at path: " + String.join(".", arrayPath), LogLevel.INFO_BLUE, filePath);
        modifyJsonStructure(filePath, (jsonObject) -> {
            JsonObject current = jsonObject;
            for(int i = 0; i < arrayPath.size(); i++) {
                String key = arrayPath.get(i);
                if(i == arrayPath.size()-1) {
                    current.add(key, new JsonArray());
                    return true;
                }
                if(!current.has(key)) {
                    current.add(key, new JsonObject());
                }
                current = current.getAsJsonObject(key);
            }
            return false;
        });
    }

    /**
     * Checks whether a JSON array at a given path contains a value.
     * @param filePath Path to the JSON file.
     * @param arrayPath List representing the path to the array.
     * @param value The value to check.
     * @return true if the array contains the value, false otherwise.
     */
    public static boolean arrayContainsValue(String filePath, List<String> arrayPath, String value) {
        log("Checking array contains value in path: " + String.join(".", arrayPath), LogLevel.INFO_BLUE, filePath);
        File jsonFile = new File(filePath);

        synchronized (getFileLock(filePath)) {
            try (FileReader reader = new FileReader(jsonFile, StandardCharsets.UTF_8)) {
                JsonArray targetArray = navigateToArray(JsonParser.parseReader(reader).getAsJsonObject(), arrayPath);
                if(targetArray != null) {
                    for(JsonElement element : targetArray) {
                        if(element.isJsonPrimitive() && element.getAsString().equals(value)) {
                            log("Value found in array", LogLevel.INFO_GREEN, filePath);
                            return true;
                        }
                    }
                }
                return false;
            } catch (Exception e) {
                log("Failed to check array contents", LogLevel.ERROR, filePath);
                Reporter.log("Root Cause: ", LogLevel.ERROR, e.getCause() != null ? e.getCause().toString() : e.getMessage());
                throw FileHelperException.of("Failed to check array contents: " + filePath, e);
            }
        }
    }

    public static <T> T parseJsonToObject(java.nio.file.Path path, Class<T> classOfT) {
        return parseJsonToObject(path != null ? path.toString() : null, classOfT);
    }

    /**
     * Parses JSON from a file into an object of the provided class.
     * @param filePath Path to the JSON file.
     * @param classOfT The class to parse the JSON into.
     * @param <T> Type parameter.
     * @return Object of type T.
     */
    public static <T> T parseJsonToObject(String filePath, Class<T> classOfT) {
        synchronized (getFileLock(filePath)) {
            try {
                String jsonContent = new String(Files.readAllBytes(Paths.get(filePath)), StandardCharsets.UTF_8);
                return new Gson().fromJson(jsonContent, classOfT);
            } catch (IOException e) {
                log("Failed to parse JSON to object", LogLevel.ERROR, filePath);
                Reporter.log("Root Cause: ", LogLevel.ERROR, e.getMessage() != null ? e.getMessage() : "Unknown error");
                throw FileHelperException.of("Failed to parse JSON to object: " + filePath, e);
            }
        }
    }

    public static <T> List<T> parseJsonToList(java.nio.file.Path path, Class<T> classOfT) {
        return parseJsonToList(path != null ? path.toString() : null, classOfT);
    }

    /**
     * Parses JSON from a file into a list of objects of the provided class.
     * @param filePath Path to the JSON file.
     * @param classOfT The class representing each object in the list.
     * @param <T> Type parameter.
     * @return List of objects of type T.
     */
    public static <T> List<T> parseJsonToList(String filePath, Class<T> classOfT) {
        synchronized (getFileLock(filePath)) {
            try {
                String jsonContent = new String(Files.readAllBytes(Paths.get(filePath)), StandardCharsets.UTF_8);
                Type listType = TypeToken.getParameterized(List.class, classOfT).getType();
                return new Gson().fromJson(jsonContent, listType);
            } catch (IOException e) {
                log("Failed to parse JSON to list", LogLevel.ERROR, filePath);
                Reporter.log("Root Cause: ", LogLevel.ERROR, e.getMessage() != null ? e.getMessage() : "Unknown error");
                throw FileHelperException.of("Failed to parse JSON to list: " + filePath, e);
            }
        }
    }

    public static boolean isValidJson(java.nio.file.Path path) {
        return isValidJson(path != null ? path.toString() : null);
    }

    /**
     * Validates whether the JSON file contains valid JSON.
     * @param filePath Path to the JSON file.
     * @return true if valid, false otherwise.
     */
    public static boolean isValidJson(String filePath) {
        synchronized (getFileLock(filePath)) {
            try (FileReader reader = new FileReader(filePath, StandardCharsets.UTF_8)) {
                JsonParser.parseReader(reader);
                return true;
            } catch (JsonSyntaxException | IOException e) {
                log("Invalid JSON format", LogLevel.ERROR, filePath);
                return false;
            }
        }
    }

    public static void prettyPrintJson(java.nio.file.Path path) {
        prettyPrintJson(path != null ? path.toString() : null);
    }

    /**
     * Pretty prints the JSON file.
     * @param filePath Path to the JSON file.
     */
    public static void prettyPrintJson(String filePath) {
        synchronized (getFileLock(filePath)) {
            try (FileReader reader = new FileReader(filePath, StandardCharsets.UTF_8)) {
                JsonElement jsonElement = JsonParser.parseReader(reader);
                String prettyJson = new GsonBuilder().setPrettyPrinting().create().toJson(jsonElement);
                Files.write(Paths.get(filePath), prettyJson.getBytes(StandardCharsets.UTF_8));
                log("Successfully formatted JSON file", LogLevel.INFO_GREEN, filePath);
            } catch (IOException e) {
                log("Failed to format JSON file", LogLevel.ERROR, filePath);
                Reporter.log("Root Cause: ", LogLevel.ERROR, e.getMessage() != null ? e.getMessage() : "Unknown error");
                throw FileHelperException.of("Failed to format JSON file: " + filePath, e);
            }
        }
    }

    public static Map<String, Integer> getJsonKeyOccurrences(java.nio.file.Path path) {
        return getJsonKeyOccurrences(path != null ? path.toString() : null);
    }

    /**
     * Counts occurrences of keys in the JSON file.
     * @param filePath Path to the JSON file.
     * @return Map of key occurrences.
     */
    public static Map<String, Integer> getJsonKeyOccurrences(String filePath) {
        Map<String, Integer> keyOccurrences = new HashMap<>();
        synchronized (getFileLock(filePath)) {
            try (FileReader reader = new FileReader(filePath, StandardCharsets.UTF_8)) {
                countKeysRecursively(JsonParser.parseReader(reader), keyOccurrences);
                log("Successfully counted key occurrences", LogLevel.INFO_GREEN, filePath);
                return keyOccurrences;
            } catch (IOException e) {
                log("Failed to count key occurrences", LogLevel.ERROR, filePath);
                Reporter.log("Root Cause: ", LogLevel.ERROR, e.getMessage() != null ? e.getMessage() : "Unknown error");
                throw FileHelperException.of("Failed to count key occurrences: " + filePath, e);
            }
        }
    }

    /**
     * Recursively counts keys in a JSON element.
     * @param element The JSON element.
     * @param keyOccurrences Map for counting key occurrences.
     */
    private static void countKeysRecursively(JsonElement element, Map<String, Integer> keyOccurrences) {
        if (element.isJsonObject()) {
            JsonObject obj = element.getAsJsonObject();
            for (Map.Entry<String, JsonElement> entry : obj.entrySet()) {
                keyOccurrences.merge(entry.getKey(), 1, Integer::sum);
                countKeysRecursively(entry.getValue(), keyOccurrences);
            }
        } else if (element.isJsonArray()) {
            JsonArray array = element.getAsJsonArray();
            for (JsonElement arrayElement : array) {
                countKeysRecursively(arrayElement, keyOccurrences);
            }
        }
    }

    public static void removeNullValues(java.nio.file.Path path) {
        removeNullValues(path != null ? path.toString() : null);
    }

    /**
     * Removes null values from the JSON file.
     * @param filePath Path to the JSON file.
     */
    public static void removeNullValues(String filePath) {
        synchronized (getFileLock(filePath)) {
            try (FileReader reader = new FileReader(filePath, StandardCharsets.UTF_8)) {
                JsonElement element = JsonParser.parseReader(reader);
                JsonElement cleaned = removeNullValuesRecursively(element);
                try (FileWriter writer = new FileWriter(filePath, StandardCharsets.UTF_8)) {
                    new GsonBuilder().setPrettyPrinting().create().toJson(cleaned, writer);
                    log("Successfully removed null values", LogLevel.INFO_GREEN, filePath);
                }
            } catch (IOException e) {
                log("Failed to remove null values", LogLevel.ERROR, filePath);
                Reporter.log("Root Cause: ", LogLevel.ERROR, e.getMessage() != null ? e.getMessage() : "Unknown error");
                throw FileHelperException.of("Failed to remove null values: " + filePath, e);
            }
        }
    }

    /**
     * Recursively removes null values from a JSON element.
     * @param element The JSON element.
     * @return The JSON element with null values removed.
     */
    private static JsonElement removeNullValuesRecursively(JsonElement element) {
        if (element.isJsonObject()) {
            JsonObject obj = element.getAsJsonObject();
            JsonObject cleaned = new JsonObject();
            for (Map.Entry<String, JsonElement> entry : obj.entrySet()) {
                if (!entry.getValue().isJsonNull()) {
                    cleaned.add(entry.getKey(), removeNullValuesRecursively(entry.getValue()));
                }
            }
            return cleaned;
        } else if (element.isJsonArray()) {
            JsonArray array = element.getAsJsonArray();
            JsonArray cleaned = new JsonArray();
            for (JsonElement arrayElement : array) {
                if (!arrayElement.isJsonNull()) {
                    cleaned.add(removeNullValuesRecursively(arrayElement));
                }
            }
            return cleaned;
        }
        return element;
    }

    /**
     * Creates a backup of the JSON file.
     * @param filePath Path to the JSON file.
     * @return Path to the backup file.
     */
    public static String backupJsonFile(String filePath) {
        try {
            File sourceFile = new File(filePath);
            if (!sourceFile.exists()) {
                log("Source file does not exist for backup: ", LogLevel.ERROR, filePath);
                throw new FileHelperException("Source file does not exist for backup: " + filePath);
            }

            String backupPath = filePath + ".backup-" + System.currentTimeMillis();
            File backupFile = new File(backupPath);

            // Ensure parent directory exists
            File parentDir = backupFile.getParentFile();
            if (parentDir != null && !parentDir.exists()) {
                parentDir.mkdirs();
            }

            synchronized (getFileLock(filePath)) {
                Files.copy(sourceFile.toPath(), backupFile.toPath());
            }

            // Verify backup was created and content matches
            if (backupFile.exists() && compareJsonFiles(filePath, backupPath)) {
                log("Successfully created backup at: ", LogLevel.INFO_GREEN, backupPath);
                return backupPath;
            } else {
                log("Failed to verify backup creation or content at: ", LogLevel.ERROR, backupPath);
                return null;
            }
        } catch (IOException e) {
            log("Failed to create backup", LogLevel.ERROR, filePath);
            Reporter.log("Root Cause: ", LogLevel.ERROR, e.getMessage() != null ? e.getMessage() : "Unknown error");
            throw FileHelperException.of("Failed to create backup: " + filePath, e);
        }
    }
}

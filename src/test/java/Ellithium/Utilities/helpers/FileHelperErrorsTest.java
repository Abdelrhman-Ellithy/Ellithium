package Ellithium.Utilities.helpers;

import org.testng.Assert;
import org.testng.annotations.AfterClass;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/** A missing, broken or unwritable test data file must fail the test and must not look like an empty file. */
public class FileHelperErrorsTest {

    private static Path dir;

    @BeforeClass
    public void createDirectory() throws IOException {
        dir = Files.createTempDirectory("file_helper_errors_");
    }

    @AfterClass(alwaysRun = true)
    public void deleteDirectory() throws IOException {
        try (var files = Files.walk(dir)) {
            files.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        }
    }

    private interface Call {
        Object on(String path) throws Exception;
    }

    private interface Action {
        void on(String path) throws Exception;
    }

    private static Object[] read(String name, Call call) {
        return new Object[]{name, call};
    }

    private static Object[] change(String name, Action action) {
        return new Object[]{name, (Call) path -> {
            action.on(path);
            return "returned normally";
        }};
    }

    @DataProvider
    public Object[][] callsThatNeedTheFile() {
        List<String> array = List.of("items");
        return new Object[][]{
                read("getCsvData", CSVHelper::getCsvData),
                read("csv readColumn", p -> CSVHelper.readColumn(p, "name")),
                read("csv readCell", p -> CSVHelper.readCell(p, 0, "name")),
                read("csv readRow", p -> CSVHelper.readRow(p, 0)),
                change("csv deleteRow", p -> CSVHelper.deleteRow(p, 0)),
                read("getExcelData", p -> ExcelHelper.getExcelData(p, "Sheet1")),
                read("excel getColumnData", p -> ExcelHelper.getColumnData(p, "Sheet1", 0)),
                read("excel getCellData", p -> ExcelHelper.getCellData(p, "Sheet1", 0, 0)),
                read("excel getRowData", p -> ExcelHelper.getRowData(p, "Sheet1", 0)),
                read("excel isSheetEmpty", p -> ExcelHelper.isSheetEmpty(p, "Sheet1")),
                read("getJsonData", p -> JsonHelper.getJsonData(p)),
                read("getJsonKeyValue", p -> JsonHelper.getJsonKeyValue(p, "key")),
                read("getNestedJsonData", JsonHelper::getNestedJsonData),
                read("getValueFromNestedPath", p -> JsonHelper.getValueFromNestedPath(p, array)),
                read("arrayContainsValue", p -> JsonHelper.arrayContainsValue(p, array, "a")),
                read("parseJsonToObject", p -> JsonHelper.parseJsonToObject(p, Map.class)),
                read("parseJsonToList", p -> JsonHelper.parseJsonToList(p, Map.class)),
                read("getJsonKeyOccurrences", p -> JsonHelper.getJsonKeyOccurrences(p)),
                read("compareJsonFiles", p -> JsonHelper.compareJsonFiles(p, p)),
                read("backupJsonFile", JsonHelper::backupJsonFile),
                change("appendToJsonArray", p -> JsonHelper.appendToJsonArray(p, array, "a")),
                change("updateNestedJsonKey", p -> JsonHelper.updateNestedJsonKey(p, array, "a")),
                change("prettyPrintJson", p -> JsonHelper.prettyPrintJson(p)),
                read("readTextFile", TextHelper::readTextFile),
                read("readFileAsString", TextHelper::readFileAsString),
                read("findLineWithKeyword", p -> TextHelper.findLineWithKeyword(p, "a")),
                read("containsKeyword", p -> TextHelper.containsKeyword(p, "a")),
                read("countLinesInFile", p -> TextHelper.countLinesInFile(p)),
                read("isEmptyFile", p -> TextHelper.isEmptyFile(p)),
                read("areFilesIdentical", p -> TextHelper.areFilesIdentical(p, p)),
                read("readLineNumber", p -> TextHelper.readLineNumber(p, 1)),
                read("readSpecificLines", p -> TextHelper.readSpecificLines(p, 1, 2)),
                read("getWordFrequency", TextHelper::getWordFrequency),
                change("deleteLine", p -> TextHelper.deleteLine(p, "a")),
                change("insertLineAt", p -> TextHelper.insertLineAt(p, 1, "a")),
                read("readPdf", PDFHelper::readPdf),
                read("getPageCount", PDFHelper::getPageCount),
                read("getPageDimensions", p -> PDFHelper.getPageDimensions(p, 0)),
                read("isEncrypted", p -> PDFHelper.isEncrypted(p, "")),
                read("comparePdfFiles", p -> PDFHelper.comparePdfFiles(p, p)),
                change("addBlankPages", p -> PDFHelper.addBlankPages(p, 1)),
        };
    }

    @Test(dataProvider = "callsThatNeedTheFile")
    public void aMissingFileIsAnErrorThatNamesTheFile(String name, Call call) {
        String missing = dir.resolve("missing-" + name.replace(' ', '-') + ".dat").toString();
        FileHelperException error = Assert.expectThrows(FileHelperException.class, () -> call.on(missing));
        Assert.assertTrue(error.getMessage().contains(missing), error.getMessage());
        Assert.assertFalse(Files.exists(Path.of(missing)), name + " must not create the file");
    }

    @Test
    public void aBrokenJsonFileIsAnError() throws IOException {
        String broken = Files.writeString(dir.resolve("broken.json"), "{\"user\": \"a\", ").toString();
        Assert.assertThrows(FileHelperException.class, () -> JsonHelper.getJsonData(broken));
        Assert.assertThrows(FileHelperException.class, () -> JsonHelper.getJsonKeyValue(broken, "user"));
        Assert.assertThrows(FileHelperException.class, () -> JsonHelper.getNestedJsonData(broken));
    }

    @Test
    public void aWrongSheetNameIsAnError() {
        String excel = dir.resolve("users.xlsx").toString();
        ExcelHelper.setExcelData(excel, "Users", List.of(Map.of("name", "Test User")));
        Assert.assertEquals(ExcelHelper.getExcelData(excel, "Users").size(), 1);
        for (Assert.ThrowingRunnable call : Arrays.<Assert.ThrowingRunnable>asList(
                () -> ExcelHelper.getExcelData(excel, "Usres"),
                () -> ExcelHelper.getCellData(excel, "Usres", 0, 0),
                () -> ExcelHelper.deleteRow(excel, "Usres", 0))) {
            FileHelperException error = Assert.expectThrows(FileHelperException.class, call);
            Assert.assertTrue(error.getMessage().contains("Usres"), error.getMessage());
        }
    }

    @Test
    public void aFileThatCannotBeWrittenIsAnError() throws IOException {
        String directory = Files.createDirectory(dir.resolve("a-directory")).toString();
        List<Map<String, String>> rows = List.of(Map.of("name", "Test User"));
        Assert.assertThrows(FileHelperException.class, () -> CSVHelper.setCsvData(directory, rows));
        Assert.assertThrows(FileHelperException.class, () -> JsonHelper.setJsonData(directory, rows));
        Assert.assertThrows(FileHelperException.class, () -> JsonHelper.setJsonKeyValue(directory, "name", "a"));
        Assert.assertThrows(FileHelperException.class, () -> TextHelper.writeTextFile(directory, List.of("a")));
        Assert.assertThrows(FileHelperException.class, () -> TextHelper.writeStringToFile(directory, "a"));
        Assert.assertThrows(FileHelperException.class, () -> PDFHelper.writePdf(directory, List.of("a")));
    }

    @Test
    public void writingStillCreatesTheFileAndItsDirectories() {
        List<Map<String, String>> rows = List.of(Map.of("name", "Test User"));
        String text = dir.resolve("new/a.txt").toString();
        TextHelper.writeTextFile(text, List.of("one", "two"));
        Assert.assertEquals(TextHelper.readTextFile(text), List.of("one", "two"));
        String json = dir.resolve("new/b.json").toString();
        JsonHelper.setJsonData(json, rows);
        Assert.assertEquals(JsonHelper.getJsonData(json), rows);
        String csv = dir.resolve("new/c.csv").toString();
        CSVHelper.setCsvData(csv, rows);
        Assert.assertEquals(CSVHelper.getCsvData(csv), rows);
    }

    @Test
    public void checksStillAnswerFalse() throws IOException {
        String missing = dir.resolve("nothing.dat").toString();
        Assert.assertFalse(JsonHelper.isValidJson(missing));
        Assert.assertFalse(JsonHelper.validateJsonKeys(missing, List.of("a")));
        Assert.assertFalse(CSVHelper.validateFileStructure(missing, List.of("a")));
        Assert.assertFalse(ExcelHelper.validateFileStructure(missing, "Sheet1", List.of("a")));
        Assert.assertEquals(TextHelper.getFileSizeBytes(missing), -1);
    }

    @Test
    public void somethingThatIsNotInTheFileIsStillNoError() throws IOException {
        String json = Files.writeString(dir.resolve("small.json"), "{\"user\": \"a\"}").toString();
        Assert.assertNull(JsonHelper.getJsonKeyValue(json, "other"));
        Assert.assertNull(JsonHelper.getValueFromNestedPath(json, List.of("other", "name")));
        String text = Files.writeString(dir.resolve("small.txt"), "one line").toString();
        Assert.assertFalse(TextHelper.containsKeyword(text, "two"));
        Assert.assertNull(TextHelper.readLineNumber(text, 9));
        Assert.assertTrue(TextHelper.isEmptyFile(Files.createFile(dir.resolve("empty.txt")).toString()));
    }
}

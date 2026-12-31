package com.bento.crm.dataimport;

import com.bento.crm.dataimport.DataImportDtos.Download;
import com.bento.crm.dataimport.DataImportDtos.EntityInfo;
import com.bento.crm.dataimport.DataImportDtos.Job;
import com.bento.crm.dataimport.DataImportDtos.Preview;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Data import: companies, contacts, products, tasks and calendar events from a CSV or XLSX file. Every call needs
 * DATA_IMPORT; importing a kind of record also needs the permission that creates it by hand, and removing an
 * import the permission that deletes it by hand.
 */
@RestController
@RequestMapping("/imports")
@RequiredArgsConstructor
@Tag(name = "Data import")
public class DataImportController {

    private static final String IMPORT = "hasAuthority('DATA_IMPORT')";
    private static final TypeReference<Map<String, Integer>> MAPPING = new TypeReference<>() {};

    private final DataImportService imports;
    private final ObjectMapper mapper;

    /** What can be imported, with the columns of each file titled in {@code lang} (en, fr or ar). */
    @GetMapping("/entities")
    @PreAuthorize(IMPORT)
    public List<EntityInfo> entities(@RequestParam(defaultValue = "en") String lang) {
        return imports.entities(lang);
    }

    @GetMapping("/entities/{entity}/sample")
    @PreAuthorize(IMPORT)
    public ResponseEntity<byte[]> sample(@PathVariable String entity, @RequestParam(defaultValue = "csv") String format,
                                         @RequestParam(defaultValue = "en") String lang) {
        return file(imports.sample(entity, format, lang));
    }

    /**
     * Checks a file without creating anything. {@code mapping} is a JSON object giving, for each column key, the
     * position of the file's column that fills it; left out, the titles of the file are matched.
     */
    @PostMapping(path = "/preview", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize(IMPORT)
    public Preview preview(@RequestParam String entity, @RequestPart("file") MultipartFile file,
                           @RequestParam(required = false) String mapping, @RequestParam(defaultValue = "en") String lang) throws IOException {
        return imports.preview(entity, file.getOriginalFilename(), file.getBytes(), mapping(mapping), lang);
    }

    /** Imports a file; the answer is the import as the history lists it. */
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize(IMPORT)
    @ResponseStatus(HttpStatus.CREATED)
    public Job run(@RequestParam String entity, @RequestPart("file") MultipartFile file,
                   @RequestParam(required = false) String mapping, @RequestParam(defaultValue = "en") String lang) throws IOException {
        return imports.run(entity, file.getOriginalFilename(), file.getBytes(), mapping(mapping), lang);
    }

    /** The organization's imports, the latest first; {@code mine} keeps the signed-in person's. */
    @GetMapping
    @PreAuthorize(IMPORT)
    public List<Job> list(@RequestParam(defaultValue = "false") boolean mine) {
        return imports.list(mine);
    }

    /** The lines an import left out, as a CSV with the reason of each. */
    @GetMapping("/{id}/errors")
    @PreAuthorize(IMPORT)
    public ResponseEntity<byte[]> errors(@PathVariable UUID id) {
        return file(imports.errorFile(id));
    }

    /** Removes the records an import created. */
    @PostMapping("/{id}/undo")
    @PreAuthorize(IMPORT)
    public Job undo(@PathVariable UUID id, @RequestParam(defaultValue = "en") String lang) {
        return imports.undo(id, lang);
    }

    private Map<String, Integer> mapping(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            return mapper.readValue(json, MAPPING);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("mapping must be a JSON object of column key to column position");
        }
    }

    private static ResponseEntity<byte[]> file(Download d) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename(d.fileName(), StandardCharsets.UTF_8).build().toString())
                .header(HttpHeaders.CONTENT_TYPE, d.contentType())
                .body(d.content());
    }
}

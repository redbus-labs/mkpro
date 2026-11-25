package com.mkpro.tools;
import java.io.File;
import java.io.InputStreamReader;
import java.io.BufferedReader;
import com.mkpro.Maker;

import com.google.adk.tools.BaseTool;
import com.google.adk.tools.ToolContext;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.Schema;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import io.reactivex.rxjava3.core.Single;
import com.mkpro.ActionLogger;
import com.mkpro.CentralMemory;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Scanner;
import java.util.Arrays;
import java.util.stream.Collectors;

import java.awt.Toolkit;
import java.awt.datatransfer.Clipboard;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.Transferable;
import java.awt.image.BufferedImage;
import javax.imageio.ImageIO;

import com.google.adk.memory.EmbeddingService;
import com.google.adk.memory.MapDBVectorStore;
import com.google.adk.memory.Vector;

import com.mkpro.utils.IndexingHelper;

public class MkProTools {

    public static final String ANSI_RESET = "\u001b[0m";
    public static final String ANSI_BLUE = "\u001b[34m";
    public static final String ANSI_YELLOW = "\u001b[33m";
    public static final String ANSI_RED = "\u001b[31m";
    public static final String ANSI_GREEN = "\u001b[32m";

    private static String apiPolicyBlockMessage(com.mkpro.api.security.ApprovalPolicy policy, String target) {
        String policyName = (policy != null) ? policy.name() : "READ_ONLY";
        return "Blocked by API " + policyName + " policy: " + target;
    }

    public static BaseTool createSearchCodebaseTool(MapDBVectorStore vectorStore, EmbeddingService embeddingService) {
        return new BaseTool(
                "search_codebase",
                "Semantically searches the codebase using vector embeddings. Use this to find relevant code snippets based on meaning."
        ) {
            @Override
            public Optional<FunctionDeclaration> declaration() {
                return Optional.of(FunctionDeclaration.builder()
                        .name(name())
                        .description(description())
                        .parameters(Schema.builder()
                                .type("OBJECT")
                                .properties(ImmutableMap.of(
                                        "query", Schema.builder()
                                                .type("STRING")
                                                .description("The search query describing what code you are looking for.")
                                                .build()
                                ))
                                .required(ImmutableList.of("query"))
                                .build())
                        .build());
            }

            @Override
            public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
                String query = (String) args.get("query");
                System.out.println(ANSI_BLUE + "[VectorSearch] Searching for: " + query + ANSI_RESET);
                
                return embeddingService.generateEmbedding(query)
                    .map(embedding -> {
                        List<Vector> results = vectorStore.searchTopNVectors( embedding, 0.0, 5); // Top 5, threshold 0.0
                        
                        if (results.isEmpty()) {
                            return Collections.singletonMap("result", "No relevant code found for query: " + query);
                        }
                        
                        StringBuilder sb = new StringBuilder();
                        sb.append("Found ").append(results.size()).append(" relevant snippets:\n\n");
                        
                        for (int i = 0; i < results.size(); i++) {
                            Vector res = results.get(i);
                            sb.append(res.getContent()); 
                            sb.append("\n\n");
                        }
                        
                        return Collections.<String, Object>singletonMap("result", sb.toString());
                    });
            }
        };
    }

    public static BaseTool createReadClipboardTool() {
        return new BaseTool(
                "read_clipboard",
                "Reads content from the system clipboard. Supports text and images. Images are saved to a temporary file."
        ) {
            @Override
            public Optional<FunctionDeclaration> declaration() {
                return Optional.of(FunctionDeclaration.builder()
                        .name(name())
                        .description(description())
                        .parameters(Schema.builder()
                                .type("OBJECT")
                                .properties(Collections.emptyMap())
                                .build())
                        .build());
            }

            @Override
            public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
                System.out.println(ANSI_BLUE + "[System] Reading clipboard..." + ANSI_RESET);
                return Single.fromCallable(() -> {
                    try {
                        if (java.awt.GraphicsEnvironment.isHeadless()) {
                             return Collections.singletonMap("error", "Cannot access clipboard in headless mode.");
                        }

                        Clipboard clipboard = Toolkit.getDefaultToolkit().getSystemClipboard();
                        Transferable contents = clipboard.getContents(null);

                        if (contents == null) {
                            return Collections.singletonMap("error", "Clipboard is empty.");
                        }

                        if (contents.isDataFlavorSupported(DataFlavor.stringFlavor)) {
                            String text = (String) contents.getTransferData(DataFlavor.stringFlavor);
                            if (text.length() > 20000) {
                                text = text.substring(0, 20000) + "\n...[truncated]";
                            }
                            return ImmutableMap.of(
                                "type", "text",
                                "content", text
                            );
                        } else if (contents.isDataFlavorSupported(DataFlavor.imageFlavor)) {
                            BufferedImage image = (BufferedImage) contents.getTransferData(DataFlavor.imageFlavor);
                            
                            String tempDir = System.getProperty("java.io.tmpdir");
                            String fileName = "clipboard_" + System.currentTimeMillis() + ".png";
                            File outputFile = new File(tempDir, fileName);
                            
                            ImageIO.write(image, "png", outputFile);
                            
                            return ImmutableMap.of(
                                "type", "image",
                                "file_path", outputFile.getAbsolutePath(),
                                "info", "Image saved to temporary file."
                            );
                        } else {
                            return Collections.singletonMap("error", "Clipboard content type not supported (only text or image).");
                        }

                    } catch (Exception e) {
                        return Collections.singletonMap("error", "Failed to read clipboard: " + e.getMessage());
                    }
                });
            }
        };
    }

    public static BaseTool createReadFileTool() {
        return new BaseTool("read_file", "Reads the content of a file. Supports text files, PDFs, DOCX, XLSX, PPTX, SVG, DXF, STL, and OBJ. For PDFs and Office docs, text is automatically extracted. Image-based PDF pages are rendered as PNG for vision analysis. Use start_line/end_line as page numbers for PDFs.") {
            @Override public Optional<FunctionDeclaration> declaration() {
                return Optional.of(FunctionDeclaration.builder().name(name()).description(description())
                    .parameters(Schema.builder().type("OBJECT")
                        .properties(ImmutableMap.of(
                            "path", Schema.builder().type("STRING").description("Path to the file").build(),
                            "start_line", Schema.builder().type("INTEGER").description("Optional: start reading from this line (1-indexed). Default: 1.").build(),
                            "end_line", Schema.builder().type("INTEGER").description("Optional: stop reading at this line. Default: reads all or up to 500 lines.").build()
                        ))
                        .required(ImmutableList.of("path")).build()).build());
            }
            @Override public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
                return Single.fromCallable(() -> {
                    String pathStr = (String) args.get("path");
                    int startLine = args.get("start_line") != null ? ((Number) args.get("start_line")).intValue() : 1;
                    int endLine = args.get("end_line") != null ? ((Number) args.get("end_line")).intValue() : -1;

                    try {
                        Path validated = com.mkpro.security.PathValidator.getInstance().validateForRead(pathStr);
                        if (!Files.exists(validated)) {
                            Path mkproPath = Paths.get("mkpro").resolve(pathStr);
                            if (Files.exists(mkproPath)) {
                                validated = mkproPath;
                            } else {
                                return Collections.singletonMap("error", "File not found: " + pathStr);
                            }
                        }
                        if (Files.isDirectory(validated)) {
                            return Collections.singletonMap("error", "Path is a directory (use list_dir instead): " + pathStr);
                        }

                        if (FileFormatReader.isSpecialFormat(pathStr)) {
                            return FileFormatReader.read(validated, startLine, endLine);
                        }

                        List<String> allLines = Files.readAllLines(validated);
                        int totalLines = allLines.size();

                        if (totalLines == 0) {
                            Map<String, Object> emptyResult = new java.util.HashMap<>();
                            emptyResult.put("content", "");
                            emptyResult.put("total_lines", 0);
                            emptyResult.put("showing_lines", "0-0");
                            return emptyResult;
                        }

                        // Clamp startLine between 1 and totalLines
                        startLine = Math.max(1, Math.min(startLine, totalLines));

                        // Clamp endLine
                        if (endLine < 0) {
                            endLine = Math.min(startLine + 499, totalLines);
                        } else {
                            endLine = Math.max(startLine, Math.min(endLine, totalLines));
                        }

                        int fromIdx = Math.max(0, startLine - 1);
                        int toIdx = Math.min(endLine, totalLines);
                        if (fromIdx > toIdx) {
                            fromIdx = toIdx;
                        }

                        List<String> lines = allLines.subList(fromIdx, toIdx);
                        String content = String.join("\n", lines);

                        Map<String, Object> result = new java.util.HashMap<>();
                        result.put("content", content);
                        result.put("total_lines", totalLines);
                        result.put("showing_lines", startLine + "-" + endLine);
                        if (endLine < totalLines) {
                            result.put("has_more", true);
                            result.put("next_start_line", endLine + 1);
                        }
                        return result;
                    } catch (SecurityException e) {
                        return Collections.singletonMap("error", (Object) e.getMessage());
                    } catch (java.nio.charset.MalformedInputException e) {
                        // Binary file — return size info instead
                        try {
                            long size = Files.size(Path.of(pathStr));
                            return Map.of("error", "Binary file (not readable as text)", "size_bytes", size);
                        } catch (Exception ex) {
                            return Collections.singletonMap("error", (Object) "Binary file, cannot read as text");
                        }
                    }
                });
            }
        };
    }

    public static BaseTool createReplaceInFileTool() {
        return new BaseTool("replace_in_file", "Replaces text in a file. Use this for surgical edits on large files.") {
            @Override public Optional<FunctionDeclaration> declaration() {
                return Optional.of(FunctionDeclaration.builder().name(name()).description(description())
                    .parameters(Schema.builder().type("OBJECT")
                        .properties(ImmutableMap.of(
                            "path", Schema.builder().type("STRING").description("Path to the file").build(),
                            "target_text", Schema.builder().type("STRING").description("The text to replace").build(),
                            "replacement_text", Schema.builder().type("STRING").description("The replacement text").build()
                        ))
                        .required(ImmutableList.of("path", "target_text", "replacement_text")).build()).build());
            }
            @Override public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
                return Single.fromCallable(() -> {
                    String pathStr = (String) args.get("path");
                    String targetText = (String) args.get("target_text");
                    String replacementText = (String) args.get("replacement_text");
                    try {
                        Path validated = com.mkpro.security.PathValidator.getInstance().validate(pathStr);
                        boolean existedBefore = Files.exists(validated);
                        String oldContent = existedBefore ? Files.readString(validated) : "";
                        String updatedContent;
                        if (oldContent.contains(targetText)) {
                            updatedContent = oldContent.replace(targetText, replacementText);
                        } else if (oldContent.replace("\r\n", "\n").contains(targetText.replace("\r\n", "\n"))) {
                            updatedContent = oldContent.replace("\r\n", "\n").replace(targetText.replace("\r\n", "\n"), replacementText.replace("\r\n", "\n"));
                        } else {
                            return Map.of("error", "target_text not found in " + pathStr);
                        }
                        
                        com.mkpro.api.engine.TurnExecutionContext turnCtx =
                                com.mkpro.api.engine.TurnExecutionContext.current();
                        if (turnCtx != null) {
                            com.mkpro.api.security.ApprovalPolicy policy = turnCtx.getApprovalPolicy();
                            if (policy != com.mkpro.api.security.ApprovalPolicy.AUTO_APPROVE) {
                                return Map.of("error", apiPolicyBlockMessage(policy, pathStr));
                            }
                            Maker.backItUp(validated.toFile());
                            Files.writeString(validated, updatedContent);
                            com.mkpro.tools.SymbolIndexTool.invalidate(validated);
                            com.mkpro.infra.mq.JobScheduleManager.getInstance().notifyFileEdited(pathStr);
                            turnCtx.recordModifiedFile(pathStr);
                            return Map.of("result", "Successfully replaced text in " + pathStr,
                                    "line_count", updatedContent.split("\r\n|\r|\n").length);
                        }

                        com.mkpro.events.EditApprovalService approvalService = com.mkpro.events.EditApprovalService.INSTANCE;
                        com.mkpro.events.MkProEventBus eventBus = com.mkpro.events.MkProEventBus.INSTANCE;

                        String proposalId = "edit-" + System.currentTimeMillis();
                        com.mkpro.events.EditProposal proposal = new com.mkpro.events.EditProposal(proposalId, pathStr, oldContent, updatedContent, !existedBefore);

                        if (approvalService == null || eventBus == null) {
                            Files.writeString(validated, updatedContent);
                            if (approvalService != null) {
                                approvalService.recordAppliedEdit(proposal, validated, existedBefore);
                            }
                            return Map.of("result", "Successfully replaced text (no approval service)", "line_count", updatedContent.split("\r\n|\r|\n").length);
                        }

                        java.util.concurrent.CompletableFuture<Boolean> future = approvalService.submitProposal(proposal);
                        eventBus.emit(com.mkpro.events.MkProEvent.editProposal(proposal));

                        boolean approved;
                        try {
                            int timeoutSec = (eventBus.hasWebSink()) ? 8 : 30;
                            approved = future.get(timeoutSec, java.util.concurrent.TimeUnit.SECONDS);
                        } catch (java.util.concurrent.TimeoutException e) {
                            approved = true;
                            approvalService.approve(proposalId);
                        }

                        if (approved) {
                            eventBus.emit(com.mkpro.events.MkProEvent.editApproved(proposalId, pathStr));
                            Maker.backItUp(validated.toFile());
                            Files.writeString(validated, updatedContent);
                            approvalService.recordAppliedEdit(proposal, validated, existedBefore);
                            return Map.of("result", "Successfully replaced text in " + pathStr, "line_count", updatedContent.split("\r\n|\r|\n").length);
                        } else {
                            eventBus.emit(com.mkpro.events.MkProEvent.editRejected(proposalId, pathStr));
                            return Map.of("error", "User rejected changes for: " + pathStr);
                        }
                    } catch (Exception e) {
                        return Map.of("error", e.getMessage());
                    }
                });
            }
        };
    }

    public static BaseTool createListDirTool() {
        return new BaseTool("list_dir", "Lists files and directories. Supports recursive listing with depth control and pagination for large directories.") {
            @Override public Optional<FunctionDeclaration> declaration() {
                return Optional.of(FunctionDeclaration.builder().name(name()).description(description())
                    .parameters(Schema.builder().type("OBJECT")
                        .properties(ImmutableMap.of(
                            "path", Schema.builder().type("STRING").description("Path to the directory (default: project root)").build(),
                            "recursive", Schema.builder().type("BOOLEAN").description("If true, list recursively. Default: false.").build(),
                            "depth", Schema.builder().type("INTEGER").description("Max depth for recursive listing (1-10). Default: 3.").build(),
                            "limit", Schema.builder().type("INTEGER").description("Max number of entries to return (for pagination). Default: 100.").build(),
                            "offset", Schema.builder().type("INTEGER").description("Skip this many entries (for pagination). Default: 0.").build()
                        ))
                        .required(ImmutableList.of("path")).build()).build());
            }
            @Override public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
                return Single.fromCallable(() -> {
                    String pathStr = args.get("path") != null ? (String) args.get("path") : ".";
                    boolean recursive = args.get("recursive") != null && Boolean.TRUE.equals(args.get("recursive"));
                    int depth = args.get("depth") != null ? ((Number) args.get("depth")).intValue() : 3;
                    int limit = args.get("limit") != null ? ((Number) args.get("limit")).intValue() : 100;
                    int offset = args.get("offset") != null ? ((Number) args.get("offset")).intValue() : 0;

                    depth = Math.max(1, Math.min(depth, 10)); // Clamp 1-10
                    limit = Math.max(1, Math.min(limit, 500)); // Clamp 1-500

                    try {
                        Path validated = com.mkpro.security.PathValidator.getInstance().validateForRead(pathStr);
                        if (!Files.isDirectory(validated)) {
                            return Collections.<String, Object>singletonMap("error", "Not a directory: " + pathStr);
                        }

                        List<String> entries = new java.util.ArrayList<>();
                        int maxDepth = recursive ? depth : 1;
                        Path root = validated;

                        try (var stream = Files.walk(validated, maxDepth)) {
                            stream.filter(p -> !p.equals(validated))
                                .filter(p -> {
                                    // Exclude common noise directories and their contents
                                    String rel = root.relativize(p).toString().replace('\\', '/');
                                    String first = rel.contains("/") ? rel.substring(0, rel.indexOf('/')) : rel;
                                    return !first.equals("node_modules") && !first.equals(".git") &&
                                           !first.equals("target") && !first.equals("build") &&
                                           !first.equals(".mkpro") && !first.equals("dist");
                                })
                                .sorted()
                                .skip(offset)
                                .limit(limit)
                                .forEach(p -> {
                                    String rel = root.relativize(p).toString().replace('\\', '/');
                                    String marker = Files.isDirectory(p) ? "/" : "";
                                    entries.add(rel + marker);
                                });
                        }

                        // Count total for pagination info
                        long total;
                        try (var countStream = Files.walk(validated, maxDepth)) {
                            total = countStream.filter(p -> !p.equals(validated))
                                .filter(p -> {
                                    String rel = root.relativize(p).toString().replace('\\', '/');
                                    String first = rel.contains("/") ? rel.substring(0, rel.indexOf('/')) : rel;
                                    return !first.equals("node_modules") && !first.equals(".git") &&
                                           !first.equals("target") && !first.equals("build") &&
                                           !first.equals(".mkpro") && !first.equals("dist");
                                })
                                .count();
                        }

                        Map<String, Object> result = new java.util.HashMap<>();
                        result.put("files", entries);
                        result.put("total", total);
                        result.put("showing", entries.size());
                        result.put("offset", offset);
                        if (offset + entries.size() < total) {
                            result.put("has_more", true);
                            result.put("next_offset", offset + limit);
                        }
                        return result;
                    } catch (SecurityException e) {
                        return Collections.<String, Object>singletonMap("error", e.getMessage());
                    }
                });
            }
        };
    }

    public static BaseTool createWriteFileTool() {
        return new BaseTool("write_file", "Writes content to a file. Shows a diff preview and requires approval before writing. Path must be within the project directory.") {
            @Override public Optional<FunctionDeclaration> declaration() {
                return Optional.of(FunctionDeclaration.builder().name(name()).description(description())
                    .parameters(Schema.builder().type("OBJECT")
                        .properties(ImmutableMap.of(
                            "path", Schema.builder().type("STRING").description("Path to the file.").build(),
                            "content", Schema.builder().type("STRING").description("Content to write.").build()))
                        .required(ImmutableList.of("path", "content")).build()).build());
            }
            @Override public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
                return Single.fromCallable(() -> {
                    String pathStr = (String) args.get("path");
                    String content = (String) args.get("content");
                    try {
                        Path validated = com.mkpro.security.PathValidator.getInstance().validate(pathStr);
                        boolean existedBefore = Files.exists(validated);
                        String oldContent = "";
                        if (existedBefore) {
                            oldContent = Files.readString(validated);
                        }

                        com.mkpro.api.engine.TurnExecutionContext turnCtx =
                                com.mkpro.api.engine.TurnExecutionContext.current();
                        if (turnCtx != null) {
                            com.mkpro.api.security.ApprovalPolicy policy = turnCtx.getApprovalPolicy();
                            if (policy != com.mkpro.api.security.ApprovalPolicy.AUTO_APPROVE) {
                                return Collections.<String, Object>singletonMap("error", apiPolicyBlockMessage(policy, pathStr));
                            }
                            if (validated.getParent() != null) Files.createDirectories(validated.getParent());
                            if (Files.exists(validated)) Maker.backItUp(validated.toFile());
                            Files.writeString(validated, content,
                                java.nio.file.StandardOpenOption.CREATE,
                                java.nio.file.StandardOpenOption.TRUNCATE_EXISTING);
                            com.mkpro.tools.SymbolIndexTool.invalidate(validated);
                            com.mkpro.infra.mq.JobScheduleManager.getInstance().notifyFileEdited(pathStr);
                            turnCtx.recordModifiedFile(pathStr);
                            return Collections.<String, Object>singletonMap("status", "File written successfully: " + pathStr);
                        }

                        // Route through approval service
                        com.mkpro.events.EditApprovalService approvalService = com.mkpro.events.EditApprovalService.INSTANCE;
                        com.mkpro.events.MkProEventBus eventBus = com.mkpro.events.MkProEventBus.INSTANCE;

                        String proposalId = "edit-" + System.currentTimeMillis();
                        com.mkpro.events.EditProposal proposal = new com.mkpro.events.EditProposal(
                            proposalId, pathStr, oldContent, content, !existedBefore);

                        if (approvalService == null || eventBus == null) {
                            // Fallback: no approval service, write directly
                            if (validated.getParent() != null) Files.createDirectories(validated.getParent());
                            Files.writeString(validated, content);
                            if (approvalService != null) {
                                approvalService.recordAppliedEdit(proposal, validated, existedBefore);
                            }
                            return Collections.<String, Object>singletonMap("status", "Success (no approval service)");
                        }

                        java.util.concurrent.CompletableFuture<Boolean> future = approvalService.submitProposal(proposal);
                        eventBus.emit(com.mkpro.events.MkProEvent.editProposal(proposal));

                        boolean approved;
                        try {
                            // In web mode, auto-approve after 5s (user sees diff post-hoc, can revert via git)
                            // In CLI mode, TerminalSink has its own 7s countdown with reject option
                            int timeoutSec = (com.mkpro.events.MkProEventBus.INSTANCE != null 
                                && com.mkpro.events.MkProEventBus.INSTANCE.hasWebSink()) ? 8 : 30;
                            approved = future.get(timeoutSec, java.util.concurrent.TimeUnit.SECONDS);
                        } catch (java.util.concurrent.TimeoutException e) {
                            approved = true;
                            approvalService.approve(proposalId);
                        }

                        if (approved) {
                            eventBus.emit(com.mkpro.events.MkProEvent.editApproved(proposalId, pathStr));
                            if (validated.getParent() != null) Files.createDirectories(validated.getParent());
                            if (Files.exists(validated)) Maker.backItUp(validated.toFile());
                            Files.writeString(validated, content,
                                java.nio.file.StandardOpenOption.CREATE,
                                java.nio.file.StandardOpenOption.TRUNCATE_EXISTING);
                            approvalService.recordAppliedEdit(proposal, validated, existedBefore);
                            return Collections.<String, Object>singletonMap("status", "File written successfully: " + pathStr);
                        } else {
                            eventBus.emit(com.mkpro.events.MkProEvent.editRejected(proposalId, pathStr));
                            return Collections.<String, Object>singletonMap("status", "User rejected changes for: " + pathStr);
                        }

                    } catch (SecurityException e) {
                        return Collections.<String, Object>singletonMap("error", e.getMessage());
                    } catch (Exception e) {
                        return Collections.<String, Object>singletonMap("error", "Write failed: " + e.getMessage());
                    }
                });
            }
        };
    }

    public static BaseTool createSafeWriteFileTool() {
        return new BaseTool(
                "safe_write_file",
                "Writes content to a file safely. It shows a preview of the changes and asks for user confirmation before overwriting."
        ) {
            @Override
            public Optional<FunctionDeclaration> declaration() {
                 return Optional.of(FunctionDeclaration.builder()
                        .name(name())
                        .description(description())
                        .parameters(Schema.builder()
                                .type("OBJECT")
                                .properties(ImmutableMap.of(
                                        "path", Schema.builder()
                                                .type("STRING")
                                                .description("The path to the file.")
                                                .build(),
                                        "content", Schema.builder()
                                                .type("STRING")
                                                .description("The content to write.")
                                                .build()
                                ))
                                .required(ImmutableList.of("path", "content"))
                                .build())
                        .build());
            }

            @Override
            public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
                String filePath = (String) args.get("path");
                if (filePath == null) {
                    filePath = (String) args.get("file_path");
                }
                final String finalFilePath = filePath;
                final String newContent = (String) args.get("content");
                
                return Single.fromCallable(() -> {
                    try {
                        // Validate path before any operation
                        Path path = com.mkpro.security.PathValidator.getInstance().validate(finalFilePath);
                        boolean existedBefore = Files.exists(path);
                        String oldContent = "";
                        if (existedBefore) {
                            oldContent = Files.readString(path);
                        }

                        // Headless API turn path: enforce policy without emitting interactive UI events
                        // or mutating interactive turn rollback snapshots.
                        com.mkpro.api.engine.TurnExecutionContext turnCtx =
                                com.mkpro.api.engine.TurnExecutionContext.current();
                        if (turnCtx != null) {
                            com.mkpro.api.security.ApprovalPolicy policy = turnCtx.getApprovalPolicy();
                            if (policy != com.mkpro.api.security.ApprovalPolicy.AUTO_APPROVE) {
                                return Collections.singletonMap("error", apiPolicyBlockMessage(policy, finalFilePath));
                            }
                            writeFile(path, newContent, finalFilePath);
                            com.mkpro.tools.SymbolIndexTool.invalidate(path);
                            com.mkpro.infra.mq.JobScheduleManager.getInstance().notifyFileEdited(finalFilePath);
                            turnCtx.recordModifiedFile(finalFilePath);
                            return Collections.singletonMap("status", "File written successfully: " + finalFilePath);
                        }

                        // Create edit proposal
                        String proposalId = "edit-" + System.currentTimeMillis();
                        com.mkpro.events.EditProposal proposal = new com.mkpro.events.EditProposal(
                            proposalId, finalFilePath, oldContent, newContent, !existedBefore);

                        // Get approval service and event bus
                        com.mkpro.events.EditApprovalService approvalService = com.mkpro.events.EditApprovalService.INSTANCE;
                        com.mkpro.events.MkProEventBus eventBus = com.mkpro.events.MkProEventBus.INSTANCE;

                        if (approvalService == null || eventBus == null) {
                            // Fallback: no event bus available, auto-approve
                            writeFile(path, newContent, finalFilePath);
                            if (approvalService != null) {
                                approvalService.recordAppliedEdit(proposal, path, existedBefore);
                            }
                            return Collections.singletonMap("status", "File written (no approval service): " + finalFilePath);
                        }

                        // Submit proposal and emit event
                        java.util.concurrent.CompletableFuture<Boolean> future = approvalService.submitProposal(proposal);
                        eventBus.emit(com.mkpro.events.MkProEvent.editProposal(proposal));

                        // Wait for approval (web: 5s auto-approve, CLI: TerminalSink has 7s countdown)
                        boolean approved;
                        try {
                            int timeoutSec = (com.mkpro.events.MkProEventBus.INSTANCE != null 
                                && com.mkpro.events.MkProEventBus.INSTANCE.hasWebSink()) ? 8 : 30;
                            approved = future.get(timeoutSec, java.util.concurrent.TimeUnit.SECONDS);
                        } catch (java.util.concurrent.TimeoutException e) {
                            // Timeout = auto-approve (headless safety)
                            approved = true;
                            approvalService.approve(proposalId);
                        }

                        if (approved) {
                            eventBus.emit(com.mkpro.events.MkProEvent.editApproved(proposalId, finalFilePath));
                            writeFile(path, newContent, finalFilePath);
                            approvalService.recordAppliedEdit(proposal, path, existedBefore);
                            return Collections.singletonMap("status", "File written successfully: " + finalFilePath);
                        } else {
                            eventBus.emit(com.mkpro.events.MkProEvent.editRejected(proposalId, finalFilePath));
                            return Collections.singletonMap("status", "User rejected changes for: " + finalFilePath);
                        }
                    } catch (Exception e) {
                        return Collections.singletonMap("error", "Write failed: " + e.getMessage());
                    }
                });
            }

            private void writeFile(Path path, String content, String filePath) throws java.io.IOException {
                if (path.getParent() != null) {
                    Files.createDirectories(path.getParent());
                }
                if (Files.exists(path)) {
                    Maker.backItUp(path.toFile());
                }
                Files.writeString(path, content,
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.TRUNCATE_EXISTING);
            }
        };
    }

    public static BaseTool createReadImageTool() {
        return new BaseTool("read_image", "Reads metadata from an image file.") {
            @Override public Optional<FunctionDeclaration> declaration() {
                return Optional.of(FunctionDeclaration.builder().name(name()).description(description())
                    .parameters(Schema.builder().type("OBJECT")
                        .properties(ImmutableMap.of("path", Schema.builder().type("STRING").build()))
                        .required(ImmutableList.of("path")).build()).build());
            }
            @Override public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
                return Single.fromCallable(() -> {
                    String pathStr = (String) args.get("path");
                    BufferedImage img = ImageIO.read(new File(pathStr));
                    String analysis = VisionTool.analyzeImageFile(Paths.get(pathStr), "Describe and extract all visible text and details from this image.");
                    int w = img != null ? img.getWidth() : -1;
                    int h = img != null ? img.getHeight() : -1;
                    return ImmutableMap.of("width", w, "height", h, "format", "unknown", "analysis", analysis != null ? analysis : "");
                });
            }
        };
    }

    public static BaseTool createImageCropTool() {
        return new BaseTool("image_crop", "Crops an image.") {
            @Override public Optional<FunctionDeclaration> declaration() {
                return Optional.of(FunctionDeclaration.builder().name(name()).description(description())
                    .parameters(Schema.builder().type("OBJECT")
                        .properties(ImmutableMap.of(
                            "path", Schema.builder().type("STRING").build(),
                            "x", Schema.builder().type("INTEGER").build(),
                            "y", Schema.builder().type("INTEGER").build(),
                            "width", Schema.builder().type("INTEGER").build(),
                            "height", Schema.builder().type("INTEGER").build()))
                        .required(ImmutableList.of("path", "x", "y", "width", "height")).build()).build());
            }
            @Override public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
                return Single.fromCallable(() -> {
                    String pathStr = (String) args.get("path");
                    com.mkpro.api.engine.TurnExecutionContext turnCtx =
                            com.mkpro.api.engine.TurnExecutionContext.current();
                    if (turnCtx != null && turnCtx.getApprovalPolicy() != com.mkpro.api.security.ApprovalPolicy.AUTO_APPROVE) {
                        return Collections.<String, Object>singletonMap("error",
                                apiPolicyBlockMessage(turnCtx.getApprovalPolicy(), pathStr));
                    }
                    int x = ((Number) args.get("x")).intValue();
                    int y = ((Number) args.get("y")).intValue();
                    int w = ((Number) args.get("width")).intValue();
                    int h = ((Number) args.get("height")).intValue();
                    BufferedImage img = ImageIO.read(new File(pathStr));
                    BufferedImage cropped = img.getSubimage(x, y, w, h);
                    File output = new File(pathStr + ".cropped.png");
                    ImageIO.write(cropped, "png", output);
                    if (turnCtx != null) {
                        turnCtx.recordModifiedFile(output.getAbsolutePath());
                    }
                    return Collections.singletonMap("cropped_path", output.getAbsolutePath());
                });
            }
        };
    }

    public static BaseTool createRunShellTool() {
        return new BaseTool("run_shell", "Executes a shell command with timeout and output limits. Commands are checked against an allowlist policy.") {
            @Override public Optional<FunctionDeclaration> declaration() {
                return Optional.of(FunctionDeclaration.builder().name(name()).description(description())
                    .parameters(Schema.builder().type("OBJECT")
                        .properties(ImmutableMap.of(
                            "command", Schema.builder().type("STRING").description("The shell command to execute.").build(),
                            "working_dir", Schema.builder().type("STRING").description("Optional working directory for command execution.").build(),
                            "timeout_seconds", Schema.builder().type("INTEGER").description("Optional timeout in seconds (default 120).").build()
                        ))
                        .required(ImmutableList.of("command")).build()).build());
            }
            @Override public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
                return Single.fromCallable(() -> {
                    String command = (String) args.get("command");
                    com.mkpro.api.engine.TurnExecutionContext turnCtx =
                            com.mkpro.api.engine.TurnExecutionContext.current();
                    if (turnCtx != null && turnCtx.getApprovalPolicy() == com.mkpro.api.security.ApprovalPolicy.READ_ONLY) {
                        Map<String, Object> blocked = new java.util.HashMap<>();
                        blocked.put("error", apiPolicyBlockMessage(
                                com.mkpro.api.security.ApprovalPolicy.READ_ONLY,
                                "shell execution is disabled in READ_ONLY mode"));
                        blocked.put("exit_code", -1);
                        return blocked;
                    }
                    String workingDir = (String) args.get("working_dir");
                    Object timeoutObj = args.get("timeout_seconds");
                    int timeout = 120;
                    if (timeoutObj instanceof Number) {
                        timeout = Math.min(((Number) timeoutObj).intValue(), 600); // Cap at 10 minutes
                    }

                    System.out.println(ANSI_BLUE + "[Shell] $ " + command + ANSI_RESET);

                    com.mkpro.security.ShellExecutor executor = new com.mkpro.security.ShellExecutor(timeout, 100 * 1024);
                    com.mkpro.security.ShellExecutor.ExecutionResult result = executor.execute(command, workingDir);

                    if (result.isTimedOut()) {
                        System.out.println(ANSI_RED + "[Shell] Command timed out after " + timeout + "s" + ANSI_RESET);
                    } else if (result.getExitCode() != 0 && result.getExitCode() != -1) {
                        System.out.println(ANSI_YELLOW + "[Shell] Exit code: " + result.getExitCode() + ANSI_RESET);
                    }

                    Map<String, Object> response = new java.util.HashMap<>();
                    response.put("output", result.toAgentResponse());
                    response.put("exit_code", result.getExitCode());
                    response.put("timed_out", result.isTimedOut());
                    response.put("truncated", result.isOutputTruncated());
                    response.put("duration_ms", result.getDurationMs());
                    return response;
                });
            }
        };
    }

    public static BaseTool createMultiProjectSearchTool(EmbeddingService embeddingService, MapDBVectorStore vectorStore) {
        return new BaseTool("multi_project_search", "Semantically searches across multiple projects.") {
            @Override public Optional<FunctionDeclaration> declaration() {
                return Optional.of(FunctionDeclaration.builder().name(name()).description(description())
                    .parameters(Schema.builder().type("OBJECT")
                        .properties(ImmutableMap.of("query", Schema.builder().type("STRING").build()))
                        .required(ImmutableList.of("query")).build()).build());
            }
            @Override public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
                String query = (String) args.get("query");
                return embeddingService.generateEmbedding(query).map(embedding -> {
                    List<Vector> results = vectorStore.searchTopNVectors(embedding, 0.0, 10);
                    return Collections.singletonMap("results", results.stream().map(Vector::getContent).collect(Collectors.toList()));
                });
            }
        };
    }
}
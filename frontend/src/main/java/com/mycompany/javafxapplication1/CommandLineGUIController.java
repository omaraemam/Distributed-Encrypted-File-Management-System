
package com.mycompany.javafxapplication1;

import javafx.application.Platform;
import javafx.fxml.FXML;
import javafx.scene.control.*;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

public class CommandLineGUIController {

    @FXML private TextField commandField;
    @FXML private TextArea outputArea;
    @FXML private Label cwdLabel;

    /** Current working directory for the shell processes */
    private Path cwd;
    /** Previous directory for `cd -` */
    private Path prevDir;

    @FXML
    private void initialize() {
        // Start in user's home (real FS, no sandbox)
        String home = System.getProperty("user.home");
        cwd = Paths.get(home).toAbsolutePath().normalize();
        prevDir = cwd;

        updateCwdLabel();
        appendLine("Welcome to the terminal emulator (real shell mode).");
        appendLine("Runs via /bin/sh -lc in: " + cwd);
        appendLine("Built-ins: cd [dir], cd -, pwd, clear, nano <file> (GUI editor).");
        appendLine("");
    }

    @FXML
    private void onRun() {
        String line = commandField.getText();
        commandField.clear();
        if (line == null || line.trim().isEmpty()) return;

        appendLine("> " + line);

        // Handle built-ins in Java; everything else goes to the shell
        if (!handleBuiltins(line.trim())) {
            runShell(line.trim());
        }
    }

    @FXML
    private void onClear() {
        outputArea.clear();
    }

    @FXML
    private void onOpenNanoDialog() {
        TextInputDialog d = new TextInputDialog();
        d.setHeaderText("nano <file>");
        d.setContentText("File to edit (absolute or relative to " + cwd + "):");
        Optional<String> res = d.showAndWait();
        if (res.isPresent() && !res.get().trim().isEmpty()) {
            handleNano(res.get().trim());
        }
    }

    @FXML
    private void onChangeDirDialog() {
        TextInputDialog d = new TextInputDialog();
        d.setHeaderText("cd <directory>");
        d.setContentText("Directory (absolute or relative to " + cwd + "):");
        Optional<String> res = d.showAndWait();
        if (res.isPresent() && !res.get().trim().isEmpty()) {
            handleCd(res.get().trim());
        }
    }

    /* ===================== Built-ins ===================== */

    private boolean handleBuiltins(String input) {
        // Normalize multiple spaces; keep quotes for cd tokenization below
        String trimmed = input.trim();

        // clear
        if ("clear".equals(trimmed)) {
            onClear();
            return true;
        }

        // pwd
        if ("pwd".equals(trimmed)) {
            appendLine(cwd.toString());
            return true;
        }

        // cd (cd, cd <dir>, cd -, cd ~, cd ~/x)
        if (trimmed.equals("cd") || trimmed.startsWith("cd ")) {
            List<String> tokens = tokenize(trimmed);
            if (tokens.size() == 1) {
                // cd -> home
                handleCd(System.getProperty("user.home"));
            } else {
                String arg = tokens.get(1);
                if ("-".equals(arg)) {
                    // swap to previous directory
                    Path tmp = cwd;
                    cwd = prevDir;
                    prevDir = tmp;
                    updateCwdLabel();
                    appendLine(cwd.toString());
                } else {
                    handleCd(arg);
                }
            }
            return true;
        }

        // nano (GUI editor)
        if (trimmed.startsWith("nano")) {
            List<String> tokens = tokenize(trimmed);
            if (tokens.size() < 2) {
                appendErr("nano: usage nano <file>");
            } else {
                handleNano(tokens.get(1));
            }
            return true;
        }

        return false; // not a built-in
    }

    private void handleCd(String arg) {
        try {
            // expand ~
            if ("~".equals(arg)) {
                arg = System.getProperty("user.home");
            } else if (arg.startsWith("~/")) {
                arg = System.getProperty("user.home") + arg.substring(1);
            }

            Path target = Paths.get(arg);
            if (!target.isAbsolute()) {
                target = cwd.resolve(target);
            }
            target = target.normalize();

            if (!Files.exists(target)) {
                appendErr("cd: no such directory: " + target);
                return;
            }
            if (!Files.isDirectory(target)) {
                appendErr("cd: not a directory: " + target);
                return;
            }

            prevDir = cwd;
            cwd = target;
            updateCwdLabel();

        } catch (Exception e) {
            appendErr("cd: " + e.getMessage());
        }
    }

    private void handleNano(String fileArg) {
        try {
            // expand ~
            if ("~".equals(fileArg)) {
                fileArg = System.getProperty("user.home");
            } else if (fileArg.startsWith("~/")) {
                fileArg = System.getProperty("user.home") + fileArg.substring(1);
            }

            Path file = Paths.get(fileArg);
            if (!file.isAbsolute()) {
                file = cwd.resolve(file);
            }
            file = file.normalize();

            String initial = "";
            if (Files.exists(file)) {
                byte[] bytes = Files.readAllBytes(file);
                initial = new String(bytes, StandardCharsets.UTF_8);
            }

            Dialog<String> dialog = new Dialog<>();
            dialog.setTitle("nano — " + file.toString());
            TextArea editor = new TextArea(initial);
            editor.setPrefRowCount(22);
            dialog.getDialogPane().setContent(editor);
            ButtonType saveBtn = new ButtonType("Save", ButtonBar.ButtonData.OK_DONE);
            ButtonType cancelBtn = new ButtonType("Cancel", ButtonBar.ButtonData.CANCEL_CLOSE);
            dialog.getDialogPane().getButtonTypes().addAll(saveBtn, cancelBtn);

            dialog.setResultConverter(bt -> bt == saveBtn ? editor.getText() : null);
            Optional<String> res = dialog.showAndWait();

            if (res.isPresent()) {
                if (file.getParent() != null) Files.createDirectories(file.getParent());
                Files.write(file, res.get().getBytes(StandardCharsets.UTF_8),
                        StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
                appendLine("nano: saved " + file);
            } else {
                appendLine("nano: cancelled");
            }
        } catch (Exception e) {
            appendErr("nano: " + e.getMessage());
        }
    }

    /* ===================== Shell execution ===================== */

    private void runShell(final String commandLine) {
        // Run in a background thread so UI stays responsive
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                Process proc = null;
                try {
                    // Use /bin/sh -lc so pipes, globs, env vars, aliases work
                    ProcessBuilder pb = new ProcessBuilder("/bin/bash", "-lc", commandLine);
                    pb.directory(new File(cwd.toString()));
                    pb.redirectErrorStream(true); // merge stderr into stdout

                    proc = pb.start();

                    BufferedReader reader = new BufferedReader(
                            new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8));

                    String line;
                    while ((line = reader.readLine()) != null) {
                        appendLine(line);
                    }

                    int exit = proc.waitFor();
                    appendLine("[exit " + exit + "]");

                } catch (Exception ex) {
                    appendErr("shell: " + ex.getMessage());
                    if (proc != null) proc.destroy();
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    /* ===================== Utilities ===================== */

    /** Tokenize with basic quote support: cp "a b.txt" "c d.txt" */
    private List<String> tokenize(String s) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"') {
                inQuotes = !inQuotes;
                continue;
            }
            if (!inQuotes && Character.isWhitespace(c)) {
                if (cur.length() > 0) {
                    out.add(cur.toString());
                    cur.setLength(0);
                }
            } else {
                cur.append(c);
            }
        }
        if (cur.length() > 0) out.add(cur.toString());
        return out;
    }

    private void updateCwdLabel() {
        cwdLabel.setText(cwd.toString());
    }

    private void append(final String s) {
        Platform.runLater(new Runnable() {
            @Override public void run() { outputArea.appendText(s); }
        });
    }
    private void appendLine(final String s) {
        Platform.runLater(new Runnable() {
            @Override public void run() { outputArea.appendText(s + System.lineSeparator()); }
        });
    }
    private void appendErr(final String s) {
        Platform.runLater(new Runnable() {
            @Override public void run() { outputArea.appendText("[error] " + s + System.lineSeparator()); }
        });
    }
}

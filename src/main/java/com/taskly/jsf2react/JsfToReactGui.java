package com.taskly.jsf2react;

import java.awt.BorderLayout;
import java.awt.Desktop;
import java.awt.FlowLayout;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import javax.swing.SwingWorker;
import javax.swing.UIManager;

/**
 * Graphical launcher for the JSF-to-React converter.
 *
 * <p>This is the class the packaged Windows .exe runs. It opens a window
 * with folder pickers, so Phil can double-click the .exe on his work
 * laptop, choose the JSF project folder and an output folder, press
 * Convert, and watch the log — no IntelliJ, no terminal and no separate
 * Java install needed (the .exe bundles a Java runtime via jpackage).</p>
 *
 * <p>Plain Java Swing only — no external dependencies, JDK 17. The GUI
 * does no conversion itself: it calls
 * {@link JsfToReactConverter#convertProject(Path, Path)}, so the GUI,
 * the .exe and the command-line version share exactly the same
 * conversion code and produce exactly the same output.</p>
 *
 * <p>Run it from IntelliJ (open this file and press Run) or from a
 * terminal: {@code java -cp target/jsf2react-1.0.0.jar
 * com.taskly.jsf2react.JsfToReactGui}. Optional arguments pre-fill the
 * fields: {@code --input <dir> --output <dir>}.</p>
 */
public class JsfToReactGui extends JFrame {

    private final JTextField inputField = new JTextField(40);
    private final JTextField outputField = new JTextField(40);
    private final JTextArea logArea = new JTextArea(18, 70);
    private final JButton convertButton = new JButton("Convert to React");
    private final JButton openReportButton = new JButton("Open conversion report");
    private final JButton openFolderButton = new JButton("Open output folder");
    private final JLabel statusLabel = new JLabel("Pick your JSF project folder and an output folder, then press Convert.");

    public JsfToReactGui(String input, String output) {
        super("Taskly JSF to React Converter");
        setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
        setLayout(new BorderLayout(8, 8));

        JPanel top = new JPanel(new GridBagLayout());
        top.setBorder(BorderFactory.createEmptyBorder(10, 10, 0, 10));
        GridBagConstraints c = new GridBagConstraints();
        c.insets = new Insets(4, 4, 4, 4);
        c.anchor = GridBagConstraints.WEST;
        c.fill = GridBagConstraints.HORIZONTAL;

        c.gridx = 0; c.gridy = 0; c.weightx = 0;
        top.add(new JLabel("JSF project folder:"), c);
        c.gridx = 1; c.weightx = 1;
        top.add(inputField, c);
        c.gridx = 2; c.weightx = 0;
        top.add(browseButton("Browse…", inputField, true), c);

        c.gridx = 0; c.gridy = 1; c.weightx = 0;
        top.add(new JLabel("Output React folder:"), c);
        c.gridx = 1; c.weightx = 1;
        top.add(outputField, c);
        c.gridx = 2; c.weightx = 0;
        top.add(browseButton("Browse…", outputField, false), c);

        c.gridx = 0; c.gridy = 2; c.gridwidth = 3;
        c.fill = GridBagConstraints.NONE;
        JPanel hint = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        hint.add(new JLabel("<html><i>Input: the folder with your .xhtml pages and Java beans. "
                + "Output: where the React project is written. "
                + "Your backend is not changed — the converter reuses your existing REST endpoints.</i></html>"));
        top.add(hint, c);
        add(top, BorderLayout.NORTH);

        logArea.setEditable(false);
        logArea.setLineWrap(false);
        add(new JScrollPane(logArea), BorderLayout.CENTER);

        JPanel bottom = new JPanel(new BorderLayout(8, 8));
        bottom.setBorder(BorderFactory.createEmptyBorder(0, 10, 10, 10));
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        buttons.add(convertButton);
        openReportButton.setEnabled(false);
        openFolderButton.setEnabled(false);
        buttons.add(openReportButton);
        buttons.add(openFolderButton);
        bottom.add(buttons, BorderLayout.NORTH);
        bottom.add(statusLabel, BorderLayout.SOUTH);
        add(bottom, BorderLayout.SOUTH);

        convertButton.addActionListener(e -> startConversion());
        openReportButton.addActionListener(e -> openReport());
        openFolderButton.addActionListener(e -> openOutputFolder());

        if (input != null && !input.isBlank()) {
            inputField.setText(input);
        }
        if (output != null && !output.isBlank()) {
            outputField.setText(output);
        }
        // If only an input folder was given, suggest a sibling output folder.
        if ((output == null || output.isBlank())
                && input != null && !input.isBlank()) {
            outputField.setText(suggestOutput(input));
        }

        pack();
        setLocationRelativeTo(null);
    }

    private JButton browseButton(String label, JTextField target, boolean suggestOutput) {
        JButton button = new JButton(label);
        button.addActionListener(e -> {
            JFileChooser chooser = new JFileChooser();
            chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
            chooser.setDialogTitle("Choose a folder");
            String current = target.getText().trim();
            if (!current.isEmpty()) {
                chooser.setCurrentDirectory(new File(current));
            }
            if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
                String chosen = chooser.getSelectedFile().getAbsolutePath();
                target.setText(chosen);
                if (suggestOutput && outputField.getText().isBlank()) {
                    outputField.setText(suggestOutput(chosen));
                }
            }
        });
        return button;
    }

    private static String suggestOutput(String input) {
        Path in = Paths.get(input);
        Path parent = in.getParent();
        String name = in.getFileName() == null ? "jsf-project" : in.getFileName().toString();
        Path out = parent == null ? Paths.get(name + "-react") : parent.resolve(name + "-react");
        return out.toString();
    }

    private void startConversion() {
        String inputText = inputField.getText().trim();
        String outputText = outputField.getText().trim();
        if (inputText.isEmpty() || outputText.isEmpty()) {
            JOptionPane.showMessageDialog(this,
                    "Please choose both an input JSF folder and an output folder.",
                    "Missing folders", JOptionPane.WARNING_MESSAGE);
            return;
        }
        Path inputDir = Paths.get(inputText);
        Path outputDir = Paths.get(outputText);
        if (!Files.isDirectory(inputDir)) {
            JOptionPane.showMessageDialog(this,
                    "Input folder does not exist or is not a directory:\n" + inputDir.toAbsolutePath()
                            + "\n\nIt should be the folder containing your .xhtml files and Java beans.",
                    "Input folder not found", JOptionPane.ERROR_MESSAGE);
            return;
        }

        convertButton.setEnabled(false);
        openReportButton.setEnabled(false);
        openFolderButton.setEnabled(false);
        logArea.setText("");
        statusLabel.setText("Converting… please wait.");

        new SwingWorker<Void, Void>() {
            private String error;

            @Override
            protected Void doInBackground() {
                // The converter writes its progress to System.out, so
                // capture it into the log area while it runs.
                PrintStream originalOut = System.out;
                PrintStream originalErr = System.err;
                PrintStream logStream = new PrintStream(new LogOutputStream(), true);
                System.setOut(logStream);
                System.setErr(logStream);
                try {
                    appendLog("JSF -> React converter\n  Input:  " + inputDir.toAbsolutePath()
                            + "\n  Output: " + outputDir.toAbsolutePath() + "\n");
                    JsfToReactConverter.convertProject(inputDir, outputDir);
                    appendLog("\nDone. Next steps are in "
                            + outputDir.resolve("CONVERSION-REPORT.md") + "\n"
                            + "To run the React app: cd " + outputDir.toAbsolutePath()
                            + " && npm install && npm run dev\n");
                } catch (IllegalArgumentException | IOException ex) {
                    error = ex.getMessage();
                    appendLog("\nError: " + error + "\n");
                } finally {
                    System.setOut(originalOut);
                    System.setErr(originalErr);
                }
                return null;
            }

            @Override
            protected void done() {
                convertButton.setEnabled(true);
                if (error == null) {
                    openReportButton.setEnabled(true);
                    openFolderButton.setEnabled(true);
                    statusLabel.setText("Done — see CONVERSION-REPORT.md in the output folder for what still needs doing by hand.");
                    JOptionPane.showMessageDialog(JsfToReactGui.this,
                            "Conversion finished.\n\nOutput: " + outputDir.toAbsolutePath()
                                    + "\n\nRead CONVERSION-REPORT.md in the output folder — "
                                    + "it lists what converted and what still needs manual work.",
                            "Conversion finished", JOptionPane.INFORMATION_MESSAGE);
                } else {
                    statusLabel.setText("Conversion failed — see the log above.");
                    JOptionPane.showMessageDialog(JsfToReactGui.this,
                            "Conversion failed:\n" + error,
                            "Conversion failed", JOptionPane.ERROR_MESSAGE);
                }
            }
        }.execute();
    }

    private void appendLog(String text) {
        SwingUtilities.invokeLater(() -> {
            logArea.append(text);
            logArea.setCaretPosition(logArea.getDocument().getLength());
        });
    }

    private void openReport() {
        Path report = Paths.get(outputField.getText().trim()).resolve("CONVERSION-REPORT.md");
        openPath(report);
    }

    private void openOutputFolder() {
        openPath(Paths.get(outputField.getText().trim()));
    }

    private void openPath(Path path) {
        try {
            if (!Desktop.isDesktopSupported() || !Files.exists(path)) {
                JOptionPane.showMessageDialog(this, "Cannot open:\n" + path,
                        "Cannot open", JOptionPane.WARNING_MESSAGE);
                return;
            }
            Desktop.getDesktop().open(path.toFile());
        } catch (IOException ex) {
            JOptionPane.showMessageDialog(this, "Could not open:\n" + path + "\n" + ex.getMessage(),
                    "Cannot open", JOptionPane.ERROR_MESSAGE);
        }
    }

    /** An OutputStream that forwards every line to the log text area. */
    private class LogOutputStream extends OutputStream {
        private final StringBuilder line = new StringBuilder();

        @Override
        public void write(int b) {
            if (b == '\n') {
                String text = line.toString();
                line.setLength(0);
                appendLog(text + "\n");
            } else if (b != '\r') {
                line.append((char) b);
            }
        }
    }

    public static void main(String[] args) {
        String input = null;
        String output = null;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--input" -> { if (i + 1 < args.length) input = args[++i]; }
                case "--output" -> { if (i + 1 < args.length) output = args[++i]; }
                default -> System.out.println("Ignoring unknown argument: " + args[i]);
            }
        }
        String in = input;
        String out = output;
        try {
            UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
        } catch (Exception ignored) {
            // Fall back to the default look and feel.
        }
        SwingUtilities.invokeLater(() -> {
            JsfToReactGui gui = new JsfToReactGui(in, out);
            gui.setVisible(true);
        });
    }
}

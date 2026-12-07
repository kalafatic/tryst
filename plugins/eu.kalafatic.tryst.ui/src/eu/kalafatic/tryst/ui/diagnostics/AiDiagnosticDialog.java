package eu.kalafatic.tryst.ui.diagnostics;

import eu.kalafatic.tryst.domain.diagnostics.AiDiagnosticExplainer;
import eu.kalafatic.tryst.domain.diagnostics.Diagnostic;
import eu.kalafatic.tryst.domain.diagnostics.DiagnosticEvidence;
import eu.kalafatic.tryst.domain.diagnostics.DiagnosticService;
import eu.kalafatic.tryst.domain.diagnostics.DiagnosticStatus;
import eu.kalafatic.tryst.domain.diagnostics.ResolutionAction;
import eu.kalafatic.tryst.domain.diagnostics.ResolutionActionType;
import eu.kalafatic.tryst.domain.diagnostics.ResolutionContext;
import eu.kalafatic.tryst.domain.diagnostics.ResolutionResult;
import eu.kalafatic.tryst.domain.diagnostics.ResolutionRisk;
import org.eclipse.jface.dialogs.Dialog;
import org.eclipse.jface.dialogs.IDialogConstants;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.swt.SWT;
import org.eclipse.swt.dnd.Clipboard;
import org.eclipse.swt.dnd.TextTransfer;
import org.eclipse.swt.dnd.Transfer;
import org.eclipse.swt.graphics.Color;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Group;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Text;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * Unified diagnostic and resolution dialog.
 *
 * <p>Presents a structured {@link Diagnostic} — problem, severity, explanation, root cause
 * with confidence, evidence, recommended and alternative solutions — and lets the user
 * apply an approved solution directly. Applying a solution never happens silently: actions
 * that change configuration require explicit confirmation, are executed through the
 * {@link DiagnosticService}, and the failed operation is re-run to prove the outcome. A
 * visible banner reports applying/verifying/success/error, and a failed resolution triggers
 * a fresh diagnosis whose updated proposals replace the stale ones.</p>
 *
 * <p>The dialog also hosts the optional AI explanation layer and a follow-up conversation
 * that keeps the diagnostic context and the action history available.</p>
 */
public class AiDiagnosticDialog extends Dialog {

    /** Re-runs the failed operation to verify a resolution. */
    public interface Verification {
        VerificationOutcome verify();
    }

    /** Produces a fresh diagnosis (and therefore fresh proposals) after a failure. */
    @FunctionalInterface
    public interface Rediagnosis {
        Diagnostic rediagnose(String failureMessage, String failureDetails);
    }

    /** Result of the post-action verification. */
    public record VerificationOutcome(boolean success, String message, String details) {
        public VerificationOutcome {
            message = message == null ? "" : message;
            details = details == null ? "" : details;
        }

        public static VerificationOutcome success(String message) {
            return new VerificationOutcome(true, message, "");
        }

        public static VerificationOutcome failure(String message, String details) {
            return new VerificationOutcome(false, message, details);
        }
    }

    private final DiagnosticService diagnosticService;
    private final AiDiagnosticExplainer explainer;
    private final ResolutionContext context;
    private final Verification verification;
    private final Rediagnosis rediagnosis;

    private final List<Button> actionButtons = new ArrayList<>();
    private final List<ResolutionAction> actions = new ArrayList<>();
    private final List<String> conversation = new ArrayList<>();

    private Diagnostic diagnostic;
    private Group solutionsGroup;
    private Label statusBanner;
    private DiagnosticStatus currentStatus = DiagnosticStatus.DETECTED;
    private String currentNote = "";
    private String currentVerificationText = "";
    private String lastFailureMessage = "";

    private Label stateLabel;
    private Label verificationLabel;
    private Text conversationArea;
    private Text questionField;
    private Text technicalArea;
    private Button applyButton;
    private Button verifyButton;
    private Button askButton;
    private Composite technicalComposite;
    private org.eclipse.swt.custom.ScrolledComposite scrolled;
    private Composite contentComposite;
    private static final int CONTENT_WIDTH = 760;

    public AiDiagnosticDialog(Shell parent, Diagnostic diagnostic,
            DiagnosticService diagnosticService, AiDiagnosticExplainer explainer,
            ResolutionContext context, Verification verification) {
        this(parent, diagnostic, diagnosticService, explainer, context, verification, null);
    }

    public AiDiagnosticDialog(Shell parent, Diagnostic diagnostic,
            DiagnosticService diagnosticService, AiDiagnosticExplainer explainer,
            ResolutionContext context, Verification verification, Rediagnosis rediagnosis) {
        super(parent);
        setShellStyle(getShellStyle() | SWT.RESIZE);
        this.diagnostic = diagnostic;
        this.diagnosticService = diagnosticService;
        this.explainer = explainer;
        this.context = context == null ? ResolutionContext.of("diagnostic") : context;
        this.verification = verification;
        this.rediagnosis = rediagnosis;
        this.actions.addAll(diagnostic != null ? diagnostic.actions() : List.of());
    }

    @Override
    protected void configureShell(Shell shell) {
        super.configureShell(shell);
        shell.setText("Diagnostic — " + (diagnostic == null ? "Unknown problem" : diagnostic.title()));
        // Bound the dialog to the screen: long diagnoses scroll inside the dialog instead
        // of growing it beyond the display.
        org.eclipse.swt.graphics.Rectangle bounds = shell.getDisplay().getPrimaryMonitor() != null
                ? shell.getDisplay().getPrimaryMonitor().getBounds()
                : shell.getDisplay().getBounds();
        int width = Math.max(620, Math.min(880, bounds.width - 160));
        int height = Math.max(440, Math.min(780, bounds.height - 140));
        shell.setSize(width, height);
        shell.setMinimumSize(560, 360);
    }

    @Override
    protected Control createDialogArea(Composite parent) {
        Composite area = (Composite) super.createDialogArea(parent);
        GridLayout layout = new GridLayout(1, false);
        layout.marginHeight = 8;
        layout.marginWidth = 8;
        area.setLayout(layout);

        if (diagnostic == null) {
            createWrappedLabel(area, "No diagnostic information is available.", true);
            return area;
        }

        // Always-visible state/feedback banner: the outcome of Apply must not be hidden
        // inside the scrollable body.
        statusBanner = new Label(area, SWT.WRAP);
        statusBanner.setLayoutData(new GridData(SWT.FILL, SWT.TOP, true, false));
        statusBanner.setFont(org.eclipse.jface.resource.JFaceResources.getFontRegistry()
                .getBold(org.eclipse.jface.resource.JFaceResources.DEFAULT_FONT));
        updateBanner();

        // Scrollable diagnosis body. The action bar stays outside the scroller so the
        // primary controls remain reachable regardless of content length.
        scrolled = new org.eclipse.swt.custom.ScrolledComposite(area, SWT.V_SCROLL);
        scrolled.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        scrolled.setExpandHorizontal(true);
        scrolled.setExpandVertical(false);
        scrolled.setShowFocusedControl(true);
        scrolled.setAlwaysShowScrollBars(false);

        contentComposite = new Composite(scrolled, SWT.NONE);
        contentComposite.setLayout(new GridLayout(1, false));
        buildBody();

        scrolled.setContent(contentComposite);
        contentComposite.setSize(contentComposite.computeSize(CONTENT_WIDTH, SWT.DEFAULT));
        scrolled.setMinSize(contentComposite.getSize());
        scrolled.addListener(SWT.Resize, e -> resizeContent());

        return area;
    }

    /**
     * (Re)builds the diagnosis body from the current {@link #diagnostic}. Called once on
     * open and again after a failed resolution has produced an updated diagnosis, so the
     * refreshed evidence and proposals replace the stale ones.
     */
    private void buildBody() {
        if (contentComposite == null || contentComposite.isDisposed()) {
            return;
        }
        for (Control child : contentComposite.getChildren()) {
            child.dispose();
        }
        actionButtons.clear();
        Composite body = contentComposite;

        // Title + severity
        Label title = new Label(body, SWT.WRAP);
        title.setText(diagnostic.title());
        title.setFont(org.eclipse.jface.resource.JFaceResources.getFontRegistry()
                .getBold(org.eclipse.jface.resource.JFaceResources.DEFAULT_FONT));
        title.setForeground(severityColor(body.getDisplay(), diagnostic));
        title.setLayoutData(new GridData(SWT.FILL, SWT.TOP, true, false));

        createWrappedLabel(body, "Severity: " + diagnostic.severity().name()
                + "    Component: " + diagnostic.component(), false);

        createSection(body, "What happened", diagnostic.explanation());

        // Root cause with explicit confidence
        Group rootCause = createGroup(body, "Root cause");
        createWrappedLabel(rootCause,
                "Confidence: " + diagnostic.confidence().name(), true);
        createWrappedLabel(rootCause, diagnostic.rootCause().isBlank()
                ? "(not established)" : diagnostic.rootCause(), false);
        createWrappedLabel(rootCause, "Expected: " + diagnostic.expectedState(), false);
        createWrappedLabel(rootCause, "Observed: " + diagnostic.observedState(), false);

        // Evidence
        Group evidence = createGroup(body, "Evidence");
        StringBuilder evidenceText = new StringBuilder();
        for (DiagnosticEvidence item : diagnostic.evidence()) {
            if (evidenceText.length() > 0) {
                evidenceText.append('\n');
            }
            evidenceText.append("• ").append(item.display());
        }
        createReadOnlyText(evidence, evidenceText.length() == 0
                ? "No supporting evidence was recorded." : evidenceText.toString(), 4);

        // Solutions
        createSolutionsSection(body);

        // Verification state
        stateLabel = new Label(body, SWT.WRAP);
        stateLabel.setText(stateText(currentStatus, currentNote));
        stateLabel.setLayoutData(new GridData(SWT.FILL, SWT.TOP, true, false));
        verificationLabel = new Label(body, SWT.WRAP);
        verificationLabel.setText(currentVerificationText);
        verificationLabel.setForeground(severityColor(body.getDisplay(),
                currentStatus == DiagnosticStatus.RESOLVED));
        verificationLabel.setLayoutData(new GridData(SWT.FILL, SWT.TOP, true, false));

        createTechnicalDetailsSection(body);
        createConversationSection(body);
        if (!conversation.isEmpty() && conversationArea != null
                && !conversationArea.isDisposed()) {
            conversationArea.setText(String.join("\n", conversation));
            conversationArea.setTopIndex(conversation.size());
        }

        contentComposite.setSize(contentComposite.computeSize(CONTENT_WIDTH, SWT.DEFAULT));
        if (scrolled != null && !scrolled.isDisposed()) {
            scrolled.setMinSize(contentComposite.getSize());
        }
    }

    /** Updates the always-visible state banner to the current status and note. */
    private void updateBanner() {
        if (statusBanner == null || statusBanner.isDisposed()) {
            return;
        }
        String prefix;
        int color;
        switch (currentStatus) {
            case APPLYING -> {
                prefix = "Applying the selected solution…";
                color = SWT.COLOR_DARK_BLUE;
            }
            case VERIFYING -> {
                prefix = "Verifying the solution…";
                color = SWT.COLOR_DARK_BLUE;
            }
            case RESOLVED -> {
                prefix = "SUCCESS — ";
                color = SWT.COLOR_DARK_GREEN;
            }
            case UNRESOLVED -> {
                prefix = "ERROR — ";
                color = SWT.COLOR_DARK_RED;
            }
            case AWAITING_APPROVAL -> {
                prefix = "Waiting for approval — ";
                color = SWT.COLOR_DARK_YELLOW;
            }
            case NO_LONGER_PRESENT -> {
                prefix = "No longer present — ";
                color = SWT.COLOR_DARK_GREEN;
            }
            default -> {
                prefix = "Problem detected — ";
                color = SWT.COLOR_WIDGET_FOREGROUND;
            }
        }
        String note = currentNote == null ? "" : currentNote.trim();
        statusBanner.setText(prefix + note);
        statusBanner.setForeground(statusBanner.getDisplay().getSystemColor(color));
        if (statusBanner.getParent() != null) {
            statusBanner.getParent().layout(true, true);
        }
    }

    /**
     * Re-wraps the scrollable body at the current viewport width and updates the scrolled
     * minimum height so the vertical scrollbar appears exactly when needed.
     */
    private void resizeContent() {
        if (scrolled == null || scrolled.isDisposed()
                || contentComposite == null || contentComposite.isDisposed()) {
            return;
        }
        int width = Math.max(320, scrolled.getClientArea().width);
        org.eclipse.swt.graphics.Point size =
                contentComposite.computeSize(width, SWT.DEFAULT, true);
        contentComposite.setSize(size);
        scrolled.setMinSize(size);
        scrolled.getParent().layout(true, true);
    }

    // ------------------------------------------------------------------
    // Sections
    // ------------------------------------------------------------------

    private void createSolutionsSection(Composite parent) {
        solutionsGroup = createGroup(parent, "Solutions");
        populateSolutions();
    }

    /** Fills the solutions group from {@link #actions}; safe to call again on refresh. */
    private void populateSolutions() {
        if (solutionsGroup == null || solutionsGroup.isDisposed()) {
            return;
        }
        for (Control child : solutionsGroup.getChildren()) {
            child.dispose();
        }
        actionButtons.clear();
        if (actions.isEmpty()) {
            createWrappedLabel(solutionsGroup, "No automated resolution is available. "
                    + "Review the technical details to correct the configuration manually.", false);
            solutionsGroup.layout(true, true);
            return;
        }
        String recommended = diagnostic.recommendedActionId();
        for (ResolutionAction action : actions) {
            Button button = new Button(solutionsGroup, SWT.RADIO);
            StringBuilder label = new StringBuilder(action.title());
            if (action.id().equals(recommended)) {
                label.append("   (recommended)");
            }
            label.append("   [risk: ").append(action.risk().name().toLowerCase()).append(']');
            button.setText(label.toString());
            button.setLayoutData(new GridData(SWT.FILL, SWT.TOP, true, false));
            button.setData(action);
            actionButtons.add(button);
            if (action.id().equals(recommended)) {
                button.setSelection(true);
            }
            String detail = action.description()
                    + (action.expectedEffect().isBlank() ? "" : "\nExpected effect: " + action.expectedEffect());
            createWrappedLabel(solutionsGroup, detail, false);
        }
        solutionsGroup.layout(true, true);
    }

    private void createTechnicalDetailsSection(Composite parent) {
        Composite toggleRow = new Composite(parent, SWT.NONE);
        toggleRow.setLayout(new GridLayout(2, false));
        toggleRow.setLayoutData(new GridData(SWT.FILL, SWT.TOP, true, false));

        Button toggle = new Button(toggleRow, SWT.CHECK);
        toggle.setText("Show technical details");
        toggle.setLayoutData(new GridData(SWT.LEFT, SWT.CENTER, false, false));

        Button copy = new Button(toggleRow, SWT.PUSH);
        copy.setText("Copy diagnostic");
        copy.addListener(SWT.Selection, e -> copyDiagnostic());

        technicalComposite = new Composite(parent, SWT.NONE);
        technicalComposite.setLayout(new GridLayout(1, false));
        technicalComposite.setLayoutData(new GridData(SWT.FILL, SWT.TOP, true, false));
        technicalArea = new Text(technicalComposite,
                SWT.BORDER | SWT.MULTI | SWT.WRAP | SWT.V_SCROLL | SWT.READ_ONLY);
        GridData data = new GridData(SWT.FILL, SWT.FILL, true, true);
        data.heightHint = 120;
        technicalArea.setLayoutData(data);
        technicalArea.setText(technicalDetails());
        technicalComposite.setVisible(false);
        ((GridData) technicalComposite.getLayoutData()).exclude = true;

        toggle.addListener(SWT.Selection, e -> {
            boolean visible = toggle.getSelection();
            technicalComposite.setVisible(visible);
            GridData gd = (GridData) technicalComposite.getLayoutData();
            gd.exclude = !visible;
            technicalComposite.getParent().layout(true, true);
            resizeContent();
        });
    }

    private void createConversationSection(Composite parent) {
        Group group = createGroup(parent, "Discussion (AI explanation)");
        conversationArea = new Text(group,
                SWT.BORDER | SWT.MULTI | SWT.WRAP | SWT.V_SCROLL | SWT.READ_ONLY);
        GridData areaData = new GridData(SWT.FILL, SWT.FILL, true, true);
        areaData.heightHint = 90;
        conversationArea.setLayoutData(areaData);
        conversationArea.setText(explainer != null && explainer.available()
                ? "Ask a question about this diagnosis (for example: \"Which solution is safest?\")."
                : "AI explanation is unavailable (no reachable provider/model). "
                        + "The deterministic diagnosis above is complete and usable.");

        Composite inputRow = new Composite(group, SWT.NONE);
        inputRow.setLayout(new GridLayout(2, false));
        inputRow.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        questionField = new Text(inputRow, SWT.BORDER | SWT.SINGLE);
        questionField.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        questionField.setEnabled(explainer != null && explainer.available());
        Button send = new Button(inputRow, SWT.PUSH);
        send.setText("Send");
        send.setEnabled(explainer != null && explainer.available());
        send.addListener(SWT.Selection, e -> askAi(questionField.getText()));
        questionField.addListener(SWT.DefaultSelection, e -> askAi(questionField.getText()));
    }

    // ------------------------------------------------------------------
    // Behaviour
    // ------------------------------------------------------------------

    private void applySelectedAction() {
        ResolutionAction action = selectedAction();
        if (action == null) {
            return;
        }
        if (DiagnosticService.requiresApproval(action)) {
            boolean confirmed = MessageDialog.openConfirm(getShell(), "Confirm resolution",
                    "Apply this solution?\n\n" + action.title() + "\n\n" + action.description()
                            + "\n\nRisk: " + action.risk().name().toLowerCase()
                            + "\nThis changes the persisted execution configuration.");
            if (!confirmed) {
                setState(DiagnosticStatus.AWAITING_APPROVAL, "The solution was not applied.");
                return;
            }
        }
        setState(DiagnosticStatus.APPLYING, "Applying: " + action.title());
        setButtonsEnabled(false);
        resolveStatus(DiagnosticStatus.APPLYING, "Applying: " + action.title());

        CompletableFuture.supplyAsync(() -> diagnosticService == null
                ? ResolutionResult.failure("The diagnostic service is unavailable.", "")
                : diagnosticService.execute(action, context))
                .whenComplete((result, error) -> Display.getDefault().asyncExec(() -> {
                    if (getShell() == null || getShell().isDisposed()) {
                        return;
                    }
                    if (error != null) {
                        String message = "The solution failed: " + error.getMessage();
                        lastFailureMessage = message;
                        setState(DiagnosticStatus.UNRESOLVED, message);
                        appendConversation(message);
                        resolveStatus(DiagnosticStatus.UNRESOLVED, message);
                        setButtonsEnabled(true);
                        refreshProposals(message, error.toString());
                        return;
                    }
                    if (result == null || !result.success()) {
                        String message = "The solution failed: "
                                + (result == null ? "no result" : result.message());
                        lastFailureMessage = message;
                        setState(DiagnosticStatus.UNRESOLVED, message);
                        appendConversation(message + (result != null
                                && !result.details().isBlank() ? " — " + result.details() : ""));
                        resolveStatus(DiagnosticStatus.UNRESOLVED, message);
                        setButtonsEnabled(true);
                        refreshProposals(message,
                                result == null ? "" : result.details());
                        return;
                    }
                    if (!result.performed()) {
                        setState(DiagnosticStatus.DETECTED, result.message());
                        appendConversation("Action: " + action.title() + " — "
                                + result.message());
                        setButtonsEnabled(true);
                        if (action.type() == ResolutionActionType.RETRY_OPERATION) {
                            // A retry has no state of its own: re-running the failed operation
                            // IS the verification.
                            runVerification();
                        }
                        return;
                    }
                    appendConversation("Action: " + action.title() + " — " + result.message());
                    runVerification();
                }));
    }

    private void runVerification() {
        if (verification == null) {
            return;
        }
        setState(DiagnosticStatus.VERIFYING, "Verifying the resolution...");
        setButtonsEnabled(false);
        resolveStatus(DiagnosticStatus.VERIFYING, "Verifying the resolution");
        CompletableFuture.supplyAsync(verification::verify)
                .whenComplete((outcome, error) -> Display.getDefault().asyncExec(() -> {
                    if (getShell() == null || getShell().isDisposed()) {
                        return;
                    }
                    if (error != null) {
                        showVerification(VerificationOutcome.failure(
                                "Verification failed: " + error.getMessage(), ""));
                        return;
                    }
                    showVerification(outcome);
                }));
    }

    private void showVerification(VerificationOutcome outcome) {
        if (outcome == null) {
            outcome = VerificationOutcome.failure("Verification produced no result.", "");
        }
        currentVerificationText = "Verification: "
                + (outcome.success() ? "RESOLVED" : "NOT RESOLVED")
                + " — " + outcome.message();
        if (verificationLabel != null && !verificationLabel.isDisposed()) {
            verificationLabel.setForeground(severityColor(getShell().getDisplay(),
                    outcome.success()));
            verificationLabel.setText(currentVerificationText);
        }
        setState(outcome.success() ? DiagnosticStatus.RESOLVED : DiagnosticStatus.UNRESOLVED,
                outcome.message());
        resolveStatus(outcome.success() ? DiagnosticStatus.RESOLVED : DiagnosticStatus.UNRESOLVED,
                outcome.message());
        appendConversation("Verification: " + (outcome.success() ? "resolved" : "not resolved")
                + " — " + outcome.message());
        getShell().layout(true, true);
        resizeContent();
        if (!outcome.success()) {
            lastFailureMessage = outcome.message();
            if (rediagnosis != null) {
                refreshProposals(outcome.message(), outcome.details());
                return;
            }
        }
        setButtonsEnabled(true);
    }

    /**
     * Re-diagnoses after a failed resolution and replaces the proposals with the new
     * ones. The failure stays visible in the banner; the user is never left with a
     * silent "nothing happened" state.
     */
    private void refreshProposals(String failureMessage, String failureDetails) {
        if (rediagnosis == null) {
            return;
        }
        lastFailureMessage = failureMessage == null ? "" : failureMessage;
        appendConversation("Re-diagnosing to produce updated proposals…");
        setButtonsEnabled(false);
        if (statusBanner != null && !statusBanner.isDisposed()) {
            statusBanner.setText("ERROR — " + lastFailureMessage
                    + " · Re-diagnosing for updated proposals…");
            statusBanner.setForeground(statusBanner.getDisplay()
                    .getSystemColor(SWT.COLOR_DARK_BLUE));
            statusBanner.getParent().layout(true, true);
        }
        CompletableFuture.supplyAsync(() -> {
            try {
                return rediagnosis.rediagnose(failureMessage, failureDetails);
            } catch (RuntimeException e) {
                return null;
            }
        }).whenComplete((updated, error) -> Display.getDefault().asyncExec(() -> {
            if (getShell() == null || getShell().isDisposed()) {
                return;
            }
            if (updated == null) {
                appendConversation("No updated diagnosis was produced; the current "
                        + "proposals remain available.");
                setButtonsEnabled(true);
                return;
            }
            applyRefreshedDiagnostic(updated);
        }));
    }

    /** Applies a fresh diagnosis and rebuilds the body and proposal list. */
    private void applyRefreshedDiagnostic(Diagnostic updated) {
        this.diagnostic = updated;
        this.actions.clear();
        this.actions.addAll(updated.actions());
        if (getShell() != null && !getShell().isDisposed()) {
            getShell().setText("Diagnostic — " + updated.title());
        }
        buildBody();
        String suffix = updated.actions().isEmpty()
                ? " No automated resolution was produced; review the updated diagnosis."
                : " " + updated.actions().size() + " updated proposal(s) are available.";
        if (statusBanner != null && !statusBanner.isDisposed()) {
            statusBanner.setText("ERROR — "
                    + (lastFailureMessage.isBlank()
                            ? "the selected solution did not work." : lastFailureMessage)
                    + suffix);
            statusBanner.setForeground(getShell().getDisplay()
                    .getSystemColor(SWT.COLOR_DARK_RED));
        }
        setButtonsEnabled(true);
        appendConversation("Updated diagnosis: " + updated.title() + " — "
                + updated.actions().size() + " proposal(s).");
        if (technicalArea != null && !technicalArea.isDisposed()) {
            technicalArea.setText(technicalDetails());
        }
        getShell().layout(true, true);
        resizeContent();
        if (scrolled != null && !scrolled.isDisposed()) {
            scrolled.setOrigin(0, 0);
        }
    }

    private void askAi(String question) {
        if (explainer == null || question == null || question.isBlank()) {
            return;
        }
        if (questionField != null && questionField.getText().equals(question)) {
            questionField.setText("");
        }
        appendConversation("You: " + question);
        if (askButton != null && !askButton.isDisposed()) {
            askButton.setEnabled(false);
        }
        CompletableFuture.supplyAsync(() -> explainer.ask(diagnostic, question, conversation))
                .whenComplete((answer, error) -> Display.getDefault().asyncExec(() -> {
                    if (askButton != null && !askButton.isDisposed()) {
                        askButton.setEnabled(explainer.available());
                    }
                    Optional<String> text = error == null ? answer : Optional.empty();
                    appendConversation(text.isPresent()
                            ? "AI: " + text.get()
                            : "AI explanation is unavailable right now. The deterministic "
                                    + "diagnosis and the proposed solutions remain valid.");
                }));
    }

    private void setState(DiagnosticStatus status, String note) {
        currentStatus = status;
        currentNote = note == null ? "" : note;
        if (stateLabel != null && !stateLabel.isDisposed()) {
            stateLabel.setText(stateText(currentStatus, currentNote));
        }
        updateBanner();
        if (getShell() != null && !getShell().isDisposed()) {
            getShell().layout(true, true);
        }
        resizeContent();
    }

    private void resolveStatus(DiagnosticStatus status, String note) {
        if (diagnosticService == null) {
            return;
        }
        diagnosticService.updateStatus(diagnostic.occurrenceId(), status, note);
    }

    private void setButtonsEnabled(boolean enabled) {
        if (applyButton != null && !applyButton.isDisposed()) {
            applyButton.setEnabled(enabled && !actions.isEmpty());
        }
        if (verifyButton != null && !verifyButton.isDisposed()) {
            verifyButton.setEnabled(enabled && verification != null);
        }
        if (askButton != null && !askButton.isDisposed()) {
            askButton.setEnabled(enabled && explainer != null && explainer.available());
        }
        for (Button button : actionButtons) {
            if (!button.isDisposed()) {
                button.setEnabled(enabled);
            }
        }
    }

    private ResolutionAction selectedAction() {
        for (Button button : actionButtons) {
            if (button.getSelection() && button.getData() instanceof ResolutionAction action) {
                return action;
            }
        }
        return actions.isEmpty() ? null : actions.get(0);
    }

    private void appendConversation(String line) {
        if (conversationArea == null || conversationArea.isDisposed()) {
            return;
        }
        conversation.add(line);
        conversationArea.setText(String.join("\n", conversation));
        conversationArea.setTopIndex(conversation.size());
    }

    private void copyDiagnostic() {
        Clipboard clipboard = new Clipboard(getShell().getDisplay());
        try {
            clipboard.setContents(new Object[]{technicalDetails()},
                    new Transfer[]{TextTransfer.getInstance()});
        } finally {
            clipboard.dispose();
        }
    }

    private String stateText(DiagnosticStatus status, String note) {
        String text = switch (status) {
            case DETECTED -> "Problem detected — review the proposed solutions.";
            case AWAITING_APPROVAL -> "Waiting for your approval.";
            case APPLYING -> "Applying the selected solution...";
            case VERIFYING -> "Verifying the solution...";
            case RESOLVED -> "Successfully resolved and verified.";
            case UNRESOLVED -> "The solution did not resolve the problem.";
            case NO_LONGER_PRESENT -> "The problem is no longer present.";
        };
        return "State: " + text + (note == null || note.isBlank() ? "" : "  (" + note + ")");
    }

    private String technicalDetails() {
        if (diagnostic == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("Diagnostic: ").append(diagnostic.id()).append('\n');
        sb.append("Occurrence: ").append(diagnostic.occurrenceId()).append('\n');
        sb.append("Category: ").append(diagnostic.category().name()).append('\n');
        sb.append("Severity: ").append(diagnostic.severity().name()).append('\n');
        sb.append("Component: ").append(diagnostic.component()).append('\n');
        sb.append("Root cause: ").append(diagnostic.rootCause()).append('\n');
        sb.append("Confidence: ").append(diagnostic.confidence().name()).append('\n');
        sb.append("Observed: ").append(diagnostic.observedState()).append('\n');
        sb.append("Expected: ").append(diagnostic.expectedState()).append('\n');
        sb.append("\nEvidence:\n");
        for (DiagnosticEvidence evidence : diagnostic.evidence()) {
            sb.append("- ").append(evidence.display()).append('\n');
        }
        sb.append("\nSolutions:\n");
        for (ResolutionAction action : diagnostic.actions()) {
            sb.append("- ").append(action.title()).append(" [").append(action.type().name())
                    .append(", risk ").append(action.risk().name()).append("]")
                    .append(action.id().equals(diagnostic.recommendedActionId())
                            ? " (recommended)" : "")
                    .append('\n');
        }
        if (!conversation.isEmpty()) {
            sb.append("\nAction history and discussion:\n");
            for (String line : conversation) {
                sb.append("- ").append(line).append('\n');
            }
        }
        if (!diagnostic.technicalDetails().isBlank()) {
            sb.append("\nTechnical details:\n").append(diagnostic.technicalDetails()).append('\n');
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // Widget helpers
    // ------------------------------------------------------------------

    private Group createGroup(Composite parent, String title) {
        Group group = new Group(parent, SWT.NONE);
        group.setText(title);
        group.setLayout(new GridLayout(1, false));
        group.setLayoutData(new GridData(SWT.FILL, SWT.TOP, true, false));
        return group;
    }

    private void createSection(Composite parent, String title, String body) {
        Group group = createGroup(parent, title);
        createWrappedLabel(group, body, false);
    }

    private void createWrappedLabel(Composite parent, String text, boolean bold) {
        Label label = new Label(parent, SWT.WRAP);
        label.setText(text == null ? "" : text);
        GridData data = new GridData(SWT.FILL, SWT.TOP, true, false);
        data.widthHint = 620;
        label.setLayoutData(data);
        if (bold) {
            label.setFont(org.eclipse.jface.resource.JFaceResources.getFontRegistry()
                    .getBold(org.eclipse.jface.resource.JFaceResources.DEFAULT_FONT));
        }
    }

    private void createReadOnlyText(Composite parent, String text, int heightInLines) {
        Text area = new Text(parent,
                SWT.BORDER | SWT.MULTI | SWT.WRAP | SWT.V_SCROLL | SWT.READ_ONLY);
        GridData data = new GridData(SWT.FILL, SWT.FILL, true, false);
        data.heightHint = heightInLines * 16;
        area.setLayoutData(data);
        area.setText(text);
    }

    private Color severityColor(Display display, Diagnostic diagnostic) {
        return switch (diagnostic.severity()) {
            case CRITICAL, ERROR -> display.getSystemColor(SWT.COLOR_DARK_RED);
            case WARNING -> display.getSystemColor(SWT.COLOR_DARK_YELLOW);
            case INFO -> display.getSystemColor(SWT.COLOR_DARK_GREEN);
        };
    }

    private Color severityColor(Display display, boolean success) {
        return success ? display.getSystemColor(SWT.COLOR_DARK_GREEN)
                : display.getSystemColor(SWT.COLOR_DARK_RED);
    }

    private static final int APPLY_ID = 2001;
    private static final int VERIFY_ID = 2002;
    private static final int ASK_ID = 2003;

    /**
     * Primary actions live in the JFace button bar: it is always visible, outside the
     * scrollable diagnosis body, so a recommended resolution can always be applied even
     * when the diagnosis is long.
     */
    @Override
    protected void createButtonsForButtonBar(Composite parent) {
        applyButton = createButton(parent, APPLY_ID, "Apply Selected Solution", true);
        applyButton.setEnabled(!actions.isEmpty());
        verifyButton = createButton(parent, VERIFY_ID, "Re-run Verification", false);
        verifyButton.setEnabled(verification != null);
        askButton = createButton(parent, ASK_ID, "Ask AI", false);
        askButton.setEnabled(explainer != null && explainer.available());
        createButton(parent, IDialogConstants.CLOSE_ID, IDialogConstants.CLOSE_LABEL, false);
    }

    @Override
    protected void buttonPressed(int buttonId) {
        switch (buttonId) {
            case APPLY_ID -> applySelectedAction();
            case VERIFY_ID -> runVerification();
            case ASK_ID -> askAi("Explain this diagnosis in practical terms.");
            case IDialogConstants.CLOSE_ID -> close();
            default -> super.buttonPressed(buttonId);
        }
    }

    /** Risk label used by callers that display a compact summary. */
    public static String summarize(Diagnostic diagnostic) {
        if (diagnostic == null) {
            return "";
        }
        return diagnostic.title() + " [" + diagnostic.severity().name() + ", root cause "
                + diagnostic.confidence().name().toLowerCase() + "]";
    }

    /** Highest risk among the offered actions (used by tests). */
    public static ResolutionRisk highestRisk(Diagnostic diagnostic) {
        ResolutionRisk worst = ResolutionRisk.LOW;
        for (ResolutionAction action : diagnostic.actions()) {
            if (action.risk().ordinal() > worst.ordinal()) {
                worst = action.risk();
            }
        }
        return worst;
    }
}

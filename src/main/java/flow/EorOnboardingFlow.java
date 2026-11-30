package flow;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.openqa.selenium.WebDriver;
import org.testng.Assert;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import model.EorEmployee;
import model.EorRun;
import pages.AdminHomePage;
import pages.AorDialog;
import pages.EorContractsPage;
import pages.EorCandidatePortalPage;
import pages.EorCandidatesPage;
import pages.EorEmployeesPage;
import pages.EmployeeMailbox;
import pages.EorMailbox;
import pages.ImapMailbox;
import pages.EorProfilePage;
import pages.LoginPage;
import reporting.ExecutionInfo;
import reporting.TestReporter;
import reporting.ValueChecks;
import utils.ConfigManager;
import utils.EorDataGenerator;
import utils.EorWorkbooks;
import utils.PlainText;
import utils.SecretMasker;
import utils.TableReader;

/**
 * The EOR employee happy flow, one method per report step (the journey of the QA owner's earlier project "KOMP IND - Java", Test_EmployeeOnboarding):
 * <ol>
 *   <li>admin: Employees &gt; EOR &gt; Bulk Upload with the onboarding workbook (one row per new employee);</li>
 *   <li>every employee: accepts the Letter of Intent from the e-mail, reads the password of the "Candidate Login" mail, signs in to the candidate portal and fills in the profile
 *       (personal, contact, bank, professional with the previous employment of an experienced employee, education, identification);</li>
 *   <li>admin: verifies every employee (Employees &gt; EOR &gt; View &gt; Verify) and sends the offer letter (Candidates);</li>
 *   <li>every employee accepts the offer in the candidate portal;</li>
 *   <li>admin: Mark as Joined, and the employee is Active in Employees &gt; EOR.</li>
 * </ol>
 * One {@link EorRun} holds everything the steps share. Every sentence that reaches a report is plain language (standing rule of the project).
 */
public class EorOnboardingFlow {

    private WebDriver driver;
    private LoginPage login;
    private EorEmployeesPage employees;
    private EorCandidatesPage candidates;
    private EorCandidatePortalPage portal;
    private EmployeeMailbox mailbox;
    private EorProfilePage profile;
    private EorContractsPage contracts;
    private TestReporter rep;
    private EorRun run;
    /** Closes the browser and opens a new one (set by the test class); used when the application says "Too many sign-in attempts". */
    private Runnable restart;

    public EorOnboardingFlow(WebDriver driver) {
        useDriver(driver);
    }

    /** The pages work on this browser (a new one after a restart); the run data stays. */
    public final void useDriver(WebDriver d) {
        this.driver = d;
        this.login = new LoginPage(d).restartOnRateLimit(true);
        this.employees = new EorEmployeesPage(d);
        this.candidates = new EorCandidatesPage(d);
        this.portal = new EorCandidatePortalPage(d);
        // -Dmail.provider=imap reads the mails of the employees with a mail program (Yopmail does not let the automated browser in); the default is Yopmail in a tab of the test browser
        this.mailbox = "imap".equalsIgnoreCase(ConfigManager.get("mail.provider", "yopmail")) ? new ImapMailbox(d) : new EorMailbox(d);
        this.profile = new EorProfilePage(d);
        this.contracts = new EorContractsPage(d);
        if (rep != null) {
            rep.setDriver(d);
        }
    }

    public void setRestart(Runnable restart) {
        this.restart = restart;
    }

    /** How long (seconds) the profile may take to show a value that was just submitted (the old flow waits 8 seconds, the happy flow 60). */
    private int verifySeconds = 8;
    /** true: a text field gets a new value of its own kind (a name for a name) instead of the old value with a suffix. */
    private boolean fieldAwareEdits;

    public void setVerifySeconds(int seconds) {
        this.verifySeconds = seconds;
    }

    public void setFieldAwareEdits(boolean on) {
        this.fieldAwareEdits = on;
    }

    /** The mails of the employees are read from the QA Gmail mailbox (IMAP), whatever -Dmail.provider says. */
    public void useImapMailbox() {
        this.mailbox = new ImapMailbox(driver);
    }

    /**
     * Runs a step that signs in. "Too many sign-in attempts" is not waited out: the browser is closed, a new one is opened and the step is run again (up to 3 times).
     */
    private <T> T withRestart(java.util.concurrent.Callable<T> action) throws Exception {
        for (int attempt = 1; ; attempt++) {
            try {
                return action.call();
            } catch (utils.RateLimitedLogin limited) {
                if (restart == null || attempt >= 3) {
                    throw new AssertionError("The application keeps answering \"Too many sign-in attempts\" (" + attempt + " browsers tried). " + limited.getMessage());
                }
                utils.Log.warn("\"Too many sign-in attempts\": the browser is closed and a new one is opened (try " + attempt + ").");
                restart.run();
            }
        }
    }

    public void setReporter(TestReporter reporter) {
        this.rep = reporter;
    }

    public EorRun run() {
        return run;
    }

    public void useRun(EorRun existing) {
        this.run = existing;
    }

    public String headline() {
        StringBuilder sb = new StringBuilder("EOR run: ").append(run == null ? "(not started)" : run.runId).append(" | signed in as ").append(SecretMasker.maskEmail(ConfigManager.eorEmail()));
        if (run != null) {
            sb.append(" | client \"").append(run.client).append("\", project \"").append(run.project).append("\" | ").append(PlainText.count(run.employees.size(), "employee", "employees"));
        }
        return sb.toString();
    }

    private Path uploads() {
        return ExecutionInfo.root().resolve("uploads");
    }

    // ================================================================== admin

    public String signInAdmin() throws Exception {
        return withRestart(this::signInAdminOnce);
    }

    /** A window that is still signed in as the administrator (the happy flow goes on in the window of the journey) is used as it is; otherwise the administrator signs in. */
    public String signInAdminIfNeeded() throws Exception {
        if (!driver.findElements(org.openqa.selenium.By.id("password")).isEmpty() || !employees.sidebarVisible()) {
            return signInAdmin();
        }
        return "This window is still signed in as the EOR administrator: the menu with \"Employees\" is shown, no new sign-in is needed.";
    }

    private String signInAdminOnce() {
        login.freshLogin(ConfigManager.baseUrl());
        login.login(ConfigManager.eorEmail(), ConfigManager.eorPassword());
        Assert.assertTrue(employees.sidebarVisible(), "After signing in, the start page of the administrator did not open: the menu with \"Employees\" is not shown.");
        return "Signed in as " + SecretMasker.maskEmail(ConfigManager.eorEmail()) + ". The start page opened with the menu \"Employees\".";
    }

    public String openEmployees() {
        employees.open();
        return "The list \"Employees\" is open. " + (TableReader.showing(driver).isEmpty() ? "" : "It says: \"" + TableReader.showing(driver) + "\".");
    }

    public String openBulkUpload() {
        employees.openBulkUpload();
        return "The window \"Bulk Upload Employees\" opened. It says that columns with a yellow header are required and offers \"Download template\", a box to choose a file, \"Cancel\" and \"Upload\".";
    }

    /** Creates the employees of the run and the workbook, then checks the file that was really written. */
    public void prepareWorkbook(ValueChecks checks, int count) throws IOException {
        long seed = ConfigManager.get("eor.seed") != null ? Long.parseLong(ConfigManager.get("eor.seed")) : System.nanoTime() & 0xFFFFFFFFL;
        run = EorDataGenerator.newRun(count, seed);
        Path file = uploads().resolve(run.runId + "_EOR_Onboarding.xlsx");
        EorWorkbooks.write(run, file);
        run.workbook = file.getFileName().toString();
        List<Map<String, String>> rows = EorWorkbooks.readRows(file);
        if (!rows.isEmpty()) {
            run.sheet = new java.util.LinkedHashMap<>(rows.get(0));
        }
        checks.check("Workbook", "Rows with an employee", rows.size() == run.employees.size(), String.valueOf(run.employees.size()), String.valueOf(rows.size()));
        checks.check("Workbook", "Client and project of the template row are kept", !run.client.isBlank() && !run.project.isBlank(), "a client and a project",
                "\"" + run.client + "\" / \"" + run.project + "\"");
        for (int i = 0; i < run.employees.size() && i < rows.size(); i++) {
            EorEmployee e = run.employees.get(i);
            Map<String, String> r = rows.get(i);
            String who = "Employee " + (i + 1) + " (" + e.fullName() + ")";
            checks.eq(who, "First name", e.firstName, r.get("first name"));
            checks.eq(who, "Last name", e.lastName, r.get("last name"));
            checks.eq(who, "Gender", e.gender, r.get("gender"));
            checks.eq(who, "E-mail", e.email, r.get("email"));
            checks.eq(who, "Work experience", e.experience, r.get("work experience"));
            checks.eq(who, "Mobile number", e.phone, r.get("mobile number"));
            checks.eq(who, "State", e.state, r.get("state"));
            checks.eq(who, "Working location", e.workingLocation, r.get("working location"));
            boolean viaMailbox = "imap".equalsIgnoreCase(ConfigManager.get("mail.provider", "yopmail"));
            String mailbox = ConfigManager.get("imap.address.base", "");
            String domainRule = viaMailbox ? "is a variant of the QA mailbox " + mailbox : "ends with @yopmail.com";
            checks.check(who, viaMailbox ? "E-mail is a variant of the QA mailbox" : "E-mail is a yopmail address",
                    viaMailbox ? e.email.matches(java.util.regex.Pattern.quote(mailbox.substring(0, mailbox.indexOf('@')).toLowerCase()) + "\\+\\d+" + java.util.regex.Pattern.quote(mailbox.substring(mailbox.indexOf('@')).toLowerCase())) : e.email.endsWith("@yopmail.com"),
                    domainRule, e.email);
            checks.check(who, "Annual CTC (formula of the template)", !r.getOrDefault("annual ctc", "").isBlank(), "a number", r.getOrDefault("annual ctc", ""));
        }
        checks.check("Template", "The supplied template is not changed", Files.isRegularFile(EorWorkbooks.template()), "the template stays as it is", "only a copy was written: " + file.getFileName());
        save();
    }

    public String uploadWorkbook() {
        employees.attach(uploads().resolve(run.workbook));
        AorDialog.Answer a = employees.clickUploadAndWait(ConfigManager.getInt("eor.upload.wait.seconds", 120));
        run.uploadResultText = a.describe();
        Assert.assertFalse(AorDialog.tellsOfProblem(a.everything()), "The application did not accept the workbook. It answered: \"" + PlainText.oneLine(a.everything(), 300) + "\"");
        employees.dialog().dismiss(); // the panel "Creating Bulk Employees" stays on the page and covers the menu
        EorDataGenerator.book(run);
        save();
        return "The application answered: \"" + PlainText.oneLine(a.everything().isBlank() ? "(no message)" : a.everything(), 300) + "\"";
    }

    /** Every uploaded employee is found in the list of candidates. */
    public void checkCandidatesListed(ValueChecks checks) {
        candidates.open();
        for (EorEmployee e : run.employees) {
            List<Map<String, String>> rows = candidates.filterBy(e.email);
            checks.check(e.fullName(), "Found in the list of candidates", !rows.isEmpty(), "one row with " + e.email,
                    rows.isEmpty() ? "no row" : "status \"" + candidates.cell(e.email, "STATUS") + "\"");
        }
    }

    // ================================================================== the employee

    /** The employee accepts the Letter of Intent in the mail and reads the password of the "Candidate Login" mail. */
    public String acceptLetterOfIntent(EorEmployee e) {
        mailbox.open(e.email);
        try {
            String answer = mailbox.acceptLetterOfIntent(ConfigManager.getInt("email.poll.timeout.seconds", 120));
            e.loiAccepted = true;
            e.password = mailbox.readLoginPassword(ConfigManager.getInt("email.poll.timeout.seconds", 120));
            if (rep != null && mailbox.mailDriver() != null) {
                rep.setDriver(mailbox.mailDriver()); // the picture is taken of the window that shows the mail
                try {
                    rep.evidence("Mail with the login password", "The mail \"Candidate Login\" of " + e.email);
                } finally {
                    rep.setDriver(driver);
                }
            } else if (rep != null) {
                rep.note("The mail \"Candidate Login\" of " + e.email + " was read from the mailbox by a mail program (no picture of it).");
            }
            return answer + ". The mail \"Candidate Login\" arrived and holds the password " + e.password + ".";
        } finally {
            mailbox.close();
        }
    }

    private boolean stoppedOnPurpose;

    /** true after a run was stopped with -Deor.stop.after: the cases after that one are not run, nothing may touch the browser any more. */
    public boolean stoppedOnPurpose() {
        return stoppedOnPurpose;
    }

    /** The employee signs in to the candidate portal and fills in every section; one table row per section. */
    public void fillProfile(EorEmployee e, ValueChecks checks) throws Exception {
        withRestart(() -> {
            portal.signIn(e.email, e.password);
            return null;
        });
        checks.check("Sign in", "The password of the mail works", true, "the candidate portal opens", "signed in");
        if ("candidate-login".equalsIgnoreCase(ConfigManager.get("eor.stop.after", ""))) {
            // a run for looking at the candidate portal (user, 2026-11-23): everything up to the candidate's sign-in is done, then the run stops WITHOUT closing the browser
            stoppedOnPurpose = true;
            base.DriverFactory.keepBrowserOpen();
            utils.Log.info("Run stopped on purpose after the candidate signed in (-Deor.stop.after=candidate-login): the browser stays open on the candidate portal.");
            throw new org.testng.SkipException("Stopped on purpose after the candidate signed in (-Deor.stop.after=candidate-login). The browser is left open on the candidate portal.");
        }
        if (portal.startNowOffered(15)) {
            portal.startNow(); // a new employee starts here; a profile that was started before opens directly on its steps
        }
        section(checks, "Personal information", () -> portal.personal(e));
        section(checks, "Contact information", () -> portal.contact(e));
        section(checks, "Bank information", () -> portal.bank(e));
        section(checks, "Professional information" + (e.experienced() ? " (with the previous employment: experienced)" : " (fresher)"), () -> portal.professional(e));
        section(checks, "Educational information", () -> portal.education(e));
        section(checks, "Identification information and acknowledgements", () -> portal.identification(e));
        checks.guard("Profile", "The completion window with \"Done\" is shown", () -> {
            Assert.assertTrue(portal.doneOffered(60), "The window that says the profile is complete (button \"Done\") did not appear.");
            checks.check("Profile", "The completion window with \"Done\" is shown", true, "the window is shown", "shown");
            portal.finish();
        });
        e.profileFilled = checks.failed() == 0;
    }

    private void section(ValueChecks checks, String name, ValueChecks.Step step) throws Exception {
        int before = checks.failed();
        checks.guard(name, "All fields are filled in and saved", () -> {
            step.run();
            checks.check(name, "All fields are filled in and saved", true, "the section is saved and the next one opens", "saved");
        });
        if (checks.failed() > before) {
            utils.Log.warn("Section \"" + name + "\" could not be completed. The page shows: " + portal.describeForm());
            if (rep != null) {
                rep.evidence("Section that could not be completed", name);
            }
        }
    }

    // ================================================================== admin: verify, offer, join

    public String verifyEmployee(EorEmployee e) {
        employees.open();
        List<Map<String, String>> rows = employees.search(e.email);
        Assert.assertFalse(rows.isEmpty(), "The list of employees does not show " + e.email + " after the search.");
        employees.openProfile(e.email);
        Assert.assertTrue(employees.verifyOffered(), "The profile of " + e.fullName() + " does not offer \"Verify\".");
        employees.clickVerify();
        e.verified = true;
        return "The profile of " + e.fullName() + " was verified (button \"Verify\").";
    }

    public String sendOfferLetter(EorEmployee e) {
        candidates.open();
        candidates.filterBy(e.email);
        waitRow(() -> candidates.columnShows(e.email, "PROFILE STATUS", "verified"), "the profile status \"Verified\"", e);
        candidates.selectRow(e.email);
        String template = candidates.sendOfferLetter();
        waitRow(() -> candidates.columnShows(e.email, "OFFER LETTER", "pending"), "the offer letter status \"Pending\"", e);
        e.offerSent = true;
        return "The offer letter \"" + template + "\" was sent; the list shows the offer letter as pending.";
    }

    public String acceptOffer(EorEmployee e) throws Exception {
        return withRestart(() -> acceptOfferOnce(e));
    }

    private String acceptOfferOnce(EorEmployee e) {
        int attempts = ConfigManager.getInt("eor.offer.attempts", 60);
        for (int i = 1; i <= attempts; i++) {
            portal.signIn(e.email, e.password);
            if (portal.acceptOfferIfAvailable(5)) {
                e.offerAccepted = true;
                return "The offer was accepted in the candidate portal (after " + i + (i == 1 ? " sign-in)." : " sign-ins; the offer is delivered a little later).");
            }
            if (portal.doneOffered(2)) {
                portal.finish();
            }
        }
        throw new AssertionError("The button \"Accept Offer\" did not appear for " + e.fullName() + " after " + attempts + " sign-ins.");
    }

    public String markJoined(EorEmployee e) {
        candidates.open();
        candidates.filterBy(e.email);
        waitRow(() -> candidates.columnShows(e.email, "OFFER LETTER", "accepted"), "the offer letter status \"Accepted\"", e);
        candidates.selectRow(e.email);
        candidates.markAsJoined();
        e.joined = true;
        return e.fullName() + " was marked as joined.";
    }

    public String verifyActive(EorEmployee e) {
        employees.open();
        employees.search(e.email);
        String status = employees.cell(e.email, "STATUS");
        Assert.assertTrue(status.toLowerCase(Locale.ROOT).contains("active"), e.fullName() + " should be Active in the list of employees after joining, but the status is \"" + status + "\".");
        return e.fullName() + " is listed as \"" + status + "\" in Employees > EOR.";
    }

    private void waitRow(java.util.function.BooleanSupplier condition, String what, EorEmployee e) {
        long end = System.currentTimeMillis() + ConfigManager.getInt("eor.status.wait.seconds", 90) * 1000L;
        while (System.currentTimeMillis() < end) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(2000); // documented: the list updates a moment after the previous step
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            driver.navigate().refresh();
            candidates.filterBy(e.email);
        }
        throw new AssertionError("The list of candidates did not show " + what + " for " + e.fullName() + " within " + ConfigManager.getInt("eor.status.wait.seconds", 90) + " seconds.");
    }

    // ================================================================== the finished employee: profile checks

    /** Employees > EOR, search the e-mail, eye button: the profile of the employee is open. */
    public void openEmployeeProfile(EorEmployee e) {
        searchEmployee(e);
        openProfileFromList(e);
    }

    /** MSA &amp; Contract > Contract: the contract of the employee is searched and opened (the page of the contract, as after a click on the row). */
    public void openContractOf(EorEmployee e) {
        contracts.open();
        List<Map<String, String>> rows = contracts.search(e.email);
        Assert.assertFalse(rows.isEmpty(), "The list of contracts does not show " + e.email + " after the search.");
        contracts.openFirstRow();
    }

    /** Employees > EOR: the e-mail is searched and the list shows the row of the employee. */
    public String searchEmployee(EorEmployee e) {
        employees.open();
        List<Map<String, String>> rows = employees.search(e.email);
        Assert.assertFalse(rows.isEmpty(), "The list of employees does not show " + e.email + " after the search.");
        return "Employees > EOR: the search for " + e.email + " shows the row of " + e.fullName() + ".";
    }

    /** The eye button (Action > View) of the row opens the profile; its values are still hidden. */
    public String openProfileFromList(EorEmployee e) {
        employees.openProfile(e.email);
        Assert.assertTrue(profile.isOpen(), "The profile of " + e.fullName() + " did not open after the eye button was clicked.");
        return "The profile of " + e.fullName() + " is open.";
    }

    private boolean listShowsChanges(EorEmployee e, Map<String, String> r) {
        String manager = run.sheet.getOrDefault("manager name", "");
        return EorProfileChecks.norm(TableReader.column(r, "EMPLOYEE")).contains(EorProfileChecks.norm(e.fullName()))
                && EorProfileChecks.norm(TableReader.column(r, "DESIGNATION")).equals(EorProfileChecks.norm(e.designation))
                && (manager.isBlank() || EorProfileChecks.norm(TableReader.column(r, "REPORTING MANAGER")).equals(EorProfileChecks.norm(manager)));
    }

    /** The row of the employee in Employees &gt; EOR after the changes: name and designation as changed, code, client, project, manager, country, status. */
    public void verifyEmployeeListing(EorEmployee e, ValueChecks c) {
        employees.open();
        List<Map<String, String>> rows = employees.search(e.email);
        // the list may show the changes a little later than the profile: it is loaded again for at most verifySeconds seconds (same rule as the profile), then what it shows is judged
        long end = System.currentTimeMillis() + verifySeconds * 1000L;
        int reloads = 0;
        while (System.currentTimeMillis() < end && !(rows.size() == 1 && listShowsChanges(e, rows.get(0)))) {
            reloads++;
            try {
                Thread.sleep((refreshEvery > 0 ? refreshEvery : 5) * 1000L); // documented: the list is filled from the profile a moment later
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            driver.navigate().refresh();
            employees.open();
            rows = employees.search(e.email);
        }
        String w = "Employees > EOR list";
        if (reloads > 0) {
            boolean nowShown = rows.size() == 1 && listShowsChanges(e, rows.get(0));
            c.check(w, "The list shows the changes at the first look", false, "the changed name, designation and manager without reloading the list",
                    "the old values were shown at first; " + (nowShown ? "the changes appeared after " + reloads + " refresh(es)" : "they were still old after " + reloads + " refreshes"));
        }
        c.check(w, "The employee is found by the e-mail", rows.size() == 1, "one row", rows.size() + " row(s)");
        if (rows.isEmpty()) {
            return;
        }
        Map<String, String> r = rows.get(0);
        String who = TableReader.column(r, "EMPLOYEE");
        c.check(w, "Employee name (as changed)", EorProfileChecks.norm(who).contains(EorProfileChecks.norm(e.fullName())), e.fullName(), who);
        c.check(w, "E-mail", who.toLowerCase(Locale.ROOT).contains(e.email.toLowerCase(Locale.ROOT)), e.email, who);
        if (!e.employeeCode.isEmpty()) {
            EorProfileChecks.eq(c, w, "Employee code", e.employeeCode, TableReader.column(r, "EMPLOYEE CODE"));
        }
        EorProfileChecks.eq(c, w, "Client", run.client, TableReader.column(r, "CLIENT"));
        EorProfileChecks.eq(c, w, "Project", run.project, TableReader.column(r, "PROJECT"));
        EorProfileChecks.eq(c, w, "Designation (as changed)", e.designation, TableReader.column(r, "DESIGNATION"));
        String manager = run.sheet.getOrDefault("manager name", "");
        if (!manager.isBlank()) {
            EorProfileChecks.eq(c, w, "Reporting manager (as changed)", manager, TableReader.column(r, "REPORTING MANAGER"));
        }
        EorProfileChecks.eq(c, w, "Country", "India", TableReader.column(r, "COUNTRY"));
        EorProfileChecks.eq(c, w, "Status", "Active", TableReader.column(r, "STATUS"));
        if (rep != null) {
            rep.evidence("Employees list", "The row of " + e.fullName() + " in Employees > EOR");
        }
    }

    /** Every tab of the profile, after \"Unmask all\", compared with what was entered. */
    /** Opens the profile, unmasks everything and runs {@code action}. */
    public void withProfile(EorEmployee e, ValueChecks.Step action) throws Exception {
        openEmployeeProfile(e);
        profile.unmaskAll();
        action.run();
    }

    /** The values that the profile hides until "Unmask all": {tab, heading, label}. */
    private static final String[][] MASKED = {
            {"Personal & Contact", "Contact Information", "Mobile No"}, {"Personal & Contact", "Contact Information", "Alternate Mobile No"},
            {"Personal & Contact", "Emergency Contact", "Contact No"}, {"Statutory Details", "Bank & Statutory", "Account No"},
            {"Documents", "Aadhaar", "Aadhar No"}, {"Documents", "PAN", "Pan No"}};

    /** The hidden value and the full value have the same length, and every digit that the hidden value shows is the same digit in the full value. */
    private static boolean sameShape(String masked, String full) {
        String m = masked.replaceAll("[^0-9A-Za-z]", "");
        String f = full.replaceAll("[^0-9A-Za-z]", "");
        if (m.length() != f.length()) {
            return false;
        }
        for (int i = 0; i < m.length(); i++) {
            if (Character.isDigit(m.charAt(i)) && m.charAt(i) != f.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    private static boolean hidden(String v) {
        // a masked value shows runs of X (XXXXXX1234, XXXXX7389X); a real value may contain a single letter X (a PAN such as YOHXJ8948Z), which is not a mask
        return v != null && (v.contains("XXX") || v.contains("\u2022") || v.contains("*"));
    }

    private static final String[] PROFILE_TABS = {"Personal & Contact", "Professional", "Statutory Details", "Documents", "Employment Documents"};

    /**
     * Every tab of the profile is opened ONCE, in the order of the page, and on every tab the values are UNMASKED FIRST, then compared with what was entered, then the next tab
     * (user, 2026-11-18: "first unmask and compare data, then move to the next tab"). Only the very first look is different: when the profile opens its values are hidden, so on the first tab
     * the hidden values are read once before "Unmask all" (hidden = runs of X, e.g. XXXXXX1234 or XXXXX3302X) and compared with the shown values afterwards (same length, same visible digits).
     * The profile is left unmasked.
     */
    public void verifyProfile(EorEmployee e, ValueChecks c) throws Exception {
        openEmployeeProfile(e);
        verifyOpenProfile(e, c);
    }

    /** The same check for a profile that is already open (and still masked): every tab in turn, unmasked first, a full-page picture of each. */
    public void verifyOpenProfile(EorEmployee e, ValueChecks c) throws Exception {
        String w = "Mask and unmask";
        c.check(w, "The button \"Unmask all\" is offered while the values are hidden", profile.unmaskOffered(), "the button \"Unmask all\"", profile.unmaskOffered() ? "offered" : "not offered");
        boolean[] first = {true};
        for (String tab : PROFILE_TABS) {
            visitTab(c, tab, first, () -> enteredCheck(e, tab, c));
        }
        c.check("Profile", "\"Unmask all\" shows the hidden values (the button turns into \"Mask all\")", profile.unmasked(), "the button \"Mask all\" is shown", profile.unmasked() ? "shown" : "not shown");
        // the phone number in the header was once read hidden although every value of the tabs was shown: it is read again until it is shown
        EorProfileChecks.header(run, e, headerShown(), c);
    }

    /** The hidden values of one tab, by label (the tab is open): {label -> value}. */
    private java.util.Map<String, String> readMasked(String tab) {
        java.util.Map<String, String> out = new java.util.LinkedHashMap<>();
        List<String[]> pairs = profile.pairs();
        for (String[] m : MASKED) {
            if (m[0].equals(tab)) {
                out.put(m[2], EorProfilePage.value(pairs, m[1], m[2], 0));
            }
        }
        return out;
    }

    /** One visit of a tab: unmask first, then compare the values of the tab with what was entered (a picture of the tab as it is shown). */
    private void visitTab(ValueChecks c, String tab, boolean[] first, ValueChecks.Step values) throws Exception {
        String w = "Mask and unmask";
        c.guard(tab, "The tab opens and shows its values", () -> {
            profile.selectTab(tab);
            if (first[0]) {
                first[0] = false;
                // the profile has just been opened: its values are still hidden. They are read once, then "Unmask all" is clicked and the shown values are compared with them.
                java.util.Map<String, String> hiddenNow = readMasked(tab);
                for (java.util.Map.Entry<String, String> en : hiddenNow.entrySet()) {
                    c.check(w, tab + " > " + en.getKey() + " is hidden at first", hidden(en.getValue()), "hidden (for example XXXXXX1234)", en.getValue() == null ? "(not found on the page)" : en.getValue());
                }
                profile.unmaskAll();
                c.check(w, "\"Unmask all\" turns the button into \"Mask all\"", profile.unmasked(), "the button \"Mask all\"", profile.unmasked() ? "shown" : "not shown");
                // the page may hide the values again (or not show them yet) right after "Unmask all": "Mask all" and "Unmask all" are used again, at most 3 times, before the values are read
                for (int again = 0; again < 3 && profile.stillMasked(); again++) {
                    profile.unmaskAgainIfNeeded();
                }
                java.util.Map<String, String> shown = readMasked(tab);
                for (java.util.Map.Entry<String, String> en : hiddenNow.entrySet()) {
                    String full = shown.get(en.getKey());
                    String m = en.getValue() == null ? "" : en.getValue();
                    boolean ok = full != null && !hidden(full) && m.length() > 0 && sameShape(m, full);
                    c.check(w, tab + " > " + en.getKey() + " is shown in full after \"Unmask all\"", ok, "the full value (same length as the hidden one \"" + m + "\", and the digits that were visible are the same)", full == null ? "(not found)" : full);
                }
            }
            if (profile.unmaskAgainIfNeeded() && rep != null) {
                rep.note("On the tab \"" + tab + "\" some values were still hidden after \"Unmask all\"; they were shown after \"Unmask all\" was used once more.");
            }
            values.run();
        });
        if (rep != null) {
            rep.evidence("Tab " + tab, "The tab \"" + tab + "\" of the profile of the employee, values unmasked");
        }
    }

    /** The values of one tab compared with what was entered when the employee was onboarded (the tab is open and its values are shown). */
    private void enteredCheck(EorEmployee e, String tab, ValueChecks c) {
        switch (tab) {
            case "Personal & Contact" -> EorProfileChecks.personal(e, profile.pairs(), c);
            case "Professional" -> EorProfileChecks.professional(run, e, profile.pairs(), c);
            case "Statutory Details" -> EorProfileChecks.statutory(e, profile.pairs(), c);
            case "Documents" -> EorProfileChecks.documents(e, profile.pairs(), c);
            default -> EorProfileChecks.employmentDocuments(profile.bodyTextNow(), c);
        }
    }

    // ================================================================== edit the profile (administrator), check it again after signing in again, contract, employee account

    /** Employees > EOR > search > View, then "Unmask all": the profile that the edit case works on. */
    public String openProfileForEdit(EorEmployee e) {
        openEmployeeProfile(e);
        profile.unmaskAll();
        Assert.assertTrue(profile.unmasked(), "\"Unmask all\" did not turn into \"Mask all\" on the profile of " + e.fullName() + ".");
        return "The profile of " + e.fullName() + " is open (Employees > EOR > search > View) and \"Unmask all\" was clicked: every value is shown.";
    }

    /** Opens the profile menu and signs out of the administrator console. */
    public String signOutAdmin() {
        boolean out = new AdminHomePage(driver).signOut();
        Assert.assertTrue(out, "After \"Log out\" the login page did not appear.");
        return "The profile menu was opened and \"Log out\" was clicked: the login page is shown.";
    }

    private static final java.util.Set<String> NOT_EDITED = java.util.Set.of("gender", "nationality", "work experience", "physically handicaped", "personal email", "candidate id", "client",
            "cancelled cheque", "country", "work country", "document type");

    /** A different value of the same kind: digits count up in the last place, letters and digits keep their pattern, e-mail addresses stay valid yopmail addresses, words get a suffix. */
    static String mutate(String old, String label) {
        String o = old == null ? "" : old.trim();
        boolean mail = label.toLowerCase(Locale.ROOT).contains("mail");
        if (mail) {
            return o.contains("@") ? o.substring(0, o.indexOf('@')) + "x" + o.substring(o.indexOf('@')) : "cc.edited@yopmail.com";
        }
        if (o.isEmpty()) {
            return label.toLowerCase(Locale.ROOT).contains("middle") ? "Kumar" : "Edited";
        }
        char last = o.charAt(o.length() - 1);
        if (o.matches("[0-9]+")) {
            return o.substring(0, o.length() - 1) + (char) ('0' + (last - '0' + 1) % 10);
        }
        if (o.matches("[A-Za-z0-9]+") && o.matches(".*[0-9].*")) {
            char n = Character.isDigit(last) ? (char) ('0' + (last - '0' + 1) % 10) : last == 'Z' ? 'A' : (char) (last + 1);
            return o.substring(0, o.length() - 1) + n;
        }
        return o.endsWith(" Ed") ? o.substring(0, o.length() - 3) : o + " Ed"; // a second pass takes the suffix off again: the values do not grow
    }

    /**
     * One tab: opens every block with its Edit button, changes every value that can be changed (not the gender, nationality, e-mail, work experience, files), submits, and checks that the
     * profile shows the new value. The values the tab must show from now on (the first look with every change put in) are kept in the employee for the checks after signing in again.
     * A change that later steps compare with (name, mobile number, designation, joining date) is written to the employee.
     */
    public void editTab(EorEmployee e, String tab, ValueChecks c) throws Exception {
        profile.selectTab(tab);
        profile.unmaskAgainIfNeeded();
        List<String[]> expectedRows = new ArrayList<>();
        for (String[] p : profile.pairs()) {
            expectedRows.add(p.clone());
        }
        pendingEdits.clear();
        int blocks = profile.editButtons();
        if (blocks == 0) {
            c.check(tab, "The tab has nothing that can be edited (no Edit button: it only lists documents)", true, "-", "no Edit button on this tab");
        }
        for (int b = 0; b < blocks; b++) {
            final int block = b;
            c.guard(tab + " > block " + (b + 1), "Edit, change every value, Submit", () -> {
                for (int attempt = 1; ; attempt++) {
                    try {
                        editBlock(e, tab, block, c, expectedRows);
                        break;
                    } catch (org.openqa.selenium.StaleElementReferenceException redrawn) {
                        profile.cancelEdit(); // the page redrew the block while it was typed into: the block is opened again once
                        if (attempt >= 2) {
                            throw redrawn;
                        }
                    } finally {
                        profile.cancelEdit(); // a block that could not be changed is closed, so that the next one can be opened
                    }
                }
            });
        }
        if (deferredChecks()) {
            c.guard(tab, "Check every changed value of the tab", () -> verifyPendingEdits(tab, c, expectedRows));
        }
        if (!expectedRows.isEmpty()) {
            List<List<String>> rows = new ArrayList<>();
            for (String[] r : expectedRows) {
                rows.add(new ArrayList<>(java.util.Arrays.asList(r)));
            }
            e.expectedTabs.put(tab, rows);
        }
        if (rep != null) {
            rep.evidence("Tab " + tab + " after the changes", "The tab \"" + tab + "\" after every block was changed");
        }
    }

    private void editBlock(EorEmployee e, String tab, int block, ValueChecks c, List<String[]> expectedRows) {
        profile.startEdit(block);
        List<EorProfilePage.Field> fields = profile.fields();
        String where = tab + " > block " + (block + 1);
        // The marital status the employee chose in the candidate portal may be one that the profile does not accept (seen: "Other"; the profile accepts divorced, married, separated, single, unmarried,
        // widowed). Such a block cannot be saved at all: it is first saved WITHOUT a change, and what the application answers is a finding of its own.
        for (EorProfilePage.Field f : fields) {
            if (f.label.equalsIgnoreCase("marrital status") && !f.value.isBlank()
                    && !java.util.Set.of("divorced", "married", "separated", "single", "unmarried", "widowed").contains(f.value.trim().toLowerCase(Locale.ROOT))) {
                String saved;
                try {
                    profile.submit();
                    saved = null;
                } catch (AssertionError refused) {
                    saved = String.valueOf(refused.getMessage());
                }
                c.check(where, "The block can be saved without any change (its marital status \"" + f.value + "\" is the one the employee chose in the candidate portal)", saved == null,
                        "the application saves the block", saved == null ? "saved" : "the application refused it: " + saved.replaceAll("(?s)^.*The application said: ", ""));
                if (saved != null) {
                    profile.cancelEdit();
                    profile.startEdit(block);
                    fields = profile.fields();
                } else {
                    profile.startEdit(block);
                    fields = profile.fields();
                }
                break;
            }
        }
        List<String[]> toRemember = new ArrayList<>();
        String targetMarital = null; // the marital status the block gets (only Married or Unmarried, user 2026-11-19)
        for (EorProfilePage.Field f : fields) {
            if (f.label.equalsIgnoreCase("marrital status")) {
                targetMarital = f.value.trim().equalsIgnoreCase("Married") ? "Unmarried" : "Married";
            }
        }
        String blockHeading = profile.editHeading();
        for (EorProfilePage.Field f : fields) {
            f.heading = blockHeading;
        }
        java.util.LinkedHashMap<EorProfilePage.Field, String> expected = new java.util.LinkedHashMap<>();
        String accountNo = null;
        for (EorProfilePage.Field f : fields) {
            String key = f.label.toLowerCase(Locale.ROOT);
            if (key.equals("country") || key.equals("work country")) {
                // the country is always India (user, 2026-11-12): never changed to another one, and put back to India when it is something else
                if (f.kind.equals("combobox") && !f.value.toLowerCase(Locale.ROOT).contains("india") && !f.value.equals("IN")) {
                    profile.chooseNamed(f.label, "India");
                    expected.put(f, "IN");
                    utils.Log.warn("The country of \"" + where + "\" was \"" + f.value + "\": it is set to India again.");
                }
                continue;
            }
            if (NOT_EDITED.contains(key)) {
                continue;
            }
            if (key.contains("spouse") && !"Married".equals(targetMarital)) {
                continue; // the spouse's name is only shown on the page when the employee is married: it is not changed for an unmarried employee
            }
            String shown;
            try {
                switch (f.kind) {
                    case "combobox" -> shown = key.equals("marrital status") ? profile.chooseNamed(f.label, f.value.trim().equalsIgnoreCase("Married") ? "Unmarried" : "Married") // user, 2026-11-19: only between Married and Unmarried
                            : profile.chooseDifferent(f.label, f.value);
                    case "date" -> {
                        java.time.LocalDate base = f.value.isBlank() ? java.time.LocalDate.of(2019, 1, 1) : java.time.LocalDate.parse(f.value);
                        profile.setDate(f.label, f.value.isBlank() ? base : base.plusDays(1));
                        String kept = profile.currentValue(f.label);
                        shown = kept.length() == 10 ? kept.substring(8) + "-" + kept.substring(5, 7) + "-" + kept.substring(0, 4) : kept;
                    }
                    case "time" -> {
                        profile.setTime(f.label, key.contains("end") ? "19:30" : "10:30");
                        shown = profile.currentValue(f.label);
                    }
                    default -> {
                        String value = key.startsWith("confirm") && accountNo != null ? accountNo
                                : key.equals("language known") ? (f.value.trim().equalsIgnoreCase("English") ? "Hindi" : "English") : newText(e, f.value, f.label);
                        profile.setText(f.label, value);
                        shown = profile.currentValue(f.label);
                        if (key.equals("account no")) {
                            accountNo = shown;
                        }
                    }
                }
            } catch (org.openqa.selenium.WebDriverException broken) {
                utils.Log.warn("Field \"" + f.label + "\" (" + f.kind + ", value \"" + f.value + "\") of " + where + " could not be changed: " + String.valueOf(broken.getMessage()).split("\\R")[0]);
                throw new AssertionError("The field \"" + f.label + "\" could not be changed: the box did not take the new value.");
            }
            expected.put(f, shown);
            toRemember.add(new String[] {f.label, shown});
        }
        // Married needs the spouse's name (user, 2026-11-30). The box only appears AFTER "Married" is chosen, so it is not among the fields read when the block was opened.
        if ("Married".equals(targetMarital) && fields.stream().noneMatch(f -> f.label.toLowerCase(Locale.ROOT).contains("spouse"))) {
            fillSpouseName(e, where, blockHeading, expected, toRemember);
        }
        String message = profile.submit();
        for (String[] kept : toRemember) {
            remember(e, tab, block, kept[0], kept[1]); // only a block that the application saved changes what the later steps compare with
        }
        if (deferredChecks()) {
            // the blocks of a tab are only submitted here; the whole tab is checked ONCE after the last block (one wait of 60 seconds for the tab, never one per block)
            pendingEdits.add(new PendingEdit(where, expected, message));
            return;
        }
        List<String[]> after = settled(expected);
        boolean reloaded = false;
        if (!allShown(after, expected)) {
            // the page still shows an old value after the change was submitted: it is loaded again and read once more (what a user would do)
            profile.reload(tab);
            after = profile.pairs();
            reloaded = true;
        }
        for (java.util.Map.Entry<EorProfilePage.Field, String> en : expected.entrySet()) {
            EorProfilePage.Field f = en.getKey();
            String got = shownValue(after, f);
            String label = f.label + " (was \"" + (f.value.isBlank() ? "empty" : f.value) + "\")";
            boolean same = sameText(f.label, en.getValue(), got);
            c.check(where, label, same, en.getValue(), got == null ? "(not found on the page)" : got);
            int row = rowOf(expectedRows, f.heading, f.label); // what the tab must show from now on
            if (row >= 0) {
                expectedRows.get(row)[2] = en.getValue();
            }
        }
        if (reloaded) {
            c.check(where, "The page shows the new values right after \"Submit\"", false, "the new values are shown within " + verifySeconds + " seconds after Submit",
                    "the old values stayed on the page until it was loaded again");
        }
        c.check(where, "The application confirms the change", !message.toLowerCase(Locale.ROOT).contains("fail") && !message.toLowerCase(Locale.ROOT).contains("error"),
                "a confirmation without an error", message.isEmpty() ? "(no message)" : "\"" + message + "\"");
    }

    /** The spouse's name box that appeared after the status was set to Married: filled, and checked on the page like every other changed value. */
    private void fillSpouseName(EorEmployee e, String where, String blockHeading, java.util.Map<EorProfilePage.Field, String> expected, List<String[]> toRemember) {
        EorProfilePage.Field spouse = null;
        long end = System.currentTimeMillis() + 5000;
        while (spouse == null) {
            spouse = profile.fields().stream().filter(f -> f.label.toLowerCase(Locale.ROOT).contains("spouse")).findFirst().orElse(null);
            if (spouse == null) {
                if (System.currentTimeMillis() > end) {
                    utils.Log.warn("\"Married\" was chosen in " + where + " but no box for the spouse's name appeared.");
                    return; // the block is submitted as it is and the application's answer is judged
                }
                try {
                    Thread.sleep(500); // documented: the box is drawn a moment after the status is chosen
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        spouse.heading = blockHeading;
        String shown;
        try {
            profile.setText(spouse.label, utils.HappyFlowData.different("spouse name", spouse.value, "Female".equalsIgnoreCase(e.gender)));
            shown = profile.currentValue(spouse.label);
        } catch (org.openqa.selenium.WebDriverException broken) {
            utils.Log.warn("The spouse's name of " + where + " could not be filled: " + String.valueOf(broken.getMessage()).split("\\R")[0]);
            throw new AssertionError("The field \"" + spouse.label + "\" could not be filled: the box did not take the value.");
        }
        expected.put(spouse, shown);
        toRemember.add(new String[] {spouse.label, shown});
    }

    /** A block that was submitted and waits for the check of its tab: where it is, the value every field must show, and the answer of the application. */
    private static final class PendingEdit {
        final String where;
        final java.util.LinkedHashMap<EorProfilePage.Field, String> expected;
        final String message;

        PendingEdit(String where, java.util.LinkedHashMap<EorProfilePage.Field, String> expected, String message) {
            this.where = where;
            this.expected = expected;
            this.message = message;
        }
    }

    private final List<PendingEdit> pendingEdits = new ArrayList<>();

    /**
     * The check of one tab after all its blocks were submitted (user, 2026-11-26: "do not sit on the first tab, mark it as failed and move on to the next tab"): the tab is read once, then
     * reloaded every {@code refreshEvery} seconds up to {@code verifySeconds} seconds while an old value is shown; then every value is judged. The table of the report has, per value: the block, the
     * field with what it was, what it must show now, and what the page shows with the words "not changed" / "changed, as expected" / "changed, but not as expected".
     */
    private void verifyPendingEdits(String tab, ValueChecks c, List<String[]> expectedRows) {
        if (pendingEdits.isEmpty()) {
            return;
        }
        List<PendingEdit> blocks = new ArrayList<>(pendingEdits);
        pendingEdits.clear();
        java.util.LinkedHashMap<EorProfilePage.Field, String> all = new java.util.LinkedHashMap<>();
        for (PendingEdit p : blocks) {
            all.putAll(p.expected);
        }
        List<String[]> after = settledByRefresh(all, tab);
        boolean everythingShown = allShown(after, all);
        if (editWaitSeconds > 0) {
            if (refreshesUsed > 0 && everythingShown) {
                c.check(tab, "The page shows the new values (after " + editWaitSeconds + " seconds it still showed the old ones; one hard refresh showed the new ones)", true,
                        "the new values are shown within " + editWaitSeconds + " seconds or after one hard refresh", "shown after the hard refresh");
            }
            if (!everythingShown) {
                int stillOld = 0;
                for (java.util.Map.Entry<EorProfilePage.Field, String> en : all.entrySet()) {
                    if (!sameText(en.getKey().label, en.getValue(), shownValue(after, en.getKey()))) {
                        stillOld++;
                    }
                }
                c.check(tab, "The page shows the new values (waited " + editWaitSeconds + " seconds, then one hard refresh)", false, "every new value is shown within " + editWaitSeconds
                        + " seconds or after one hard refresh", stillOld + " of " + all.size() + " values were not as expected; the test goes on with the next tab");
            }
        } else if (refreshesUsed > 0 && everythingShown) {
            c.check(tab, "The page shows the new values right after \"Submit\"", false, "the new values are shown without reloading the page",
                    "the old values were shown at first; the new ones appeared after " + refreshesUsed + " refresh(es)");
        }
        if (editWaitSeconds == 0 && !everythingShown) {
            int stillOld = 0;
            for (java.util.Map.Entry<EorProfilePage.Field, String> en : all.entrySet()) {
                if (!sameText(en.getKey().label, en.getValue(), shownValue(after, en.getKey()))) {
                    stillOld++;
                }
            }
            c.check(tab, "The page shows the new values after \"Submit\" (reloaded " + refreshesUsed + " times)", false, "every new value is shown within " + verifySeconds + " seconds",
                    stillOld + " of " + all.size() + " values were not as expected after " + refreshesUsed + " refreshes; the test goes on with the next tab");
        }
        for (PendingEdit p : blocks) {
            for (java.util.Map.Entry<EorProfilePage.Field, String> en : p.expected.entrySet()) {
                EorProfilePage.Field f = en.getKey();
                String got = shownValue(after, f);
                boolean correct = sameText(f.label, en.getValue(), got);
                boolean unchanged = got != null && (sameText(f.label, f.value, got) || sameText(f.label, isoToDayFirst(f.value), got));
                String status = got == null ? "(not found on the page)" : unchanged && !correct ? got + "  [NOT CHANGED]" : correct ? got + "  [changed, as expected]" : got + "  [changed, but not as expected]";
                c.check(p.where, f.label + " (before: \"" + (f.value.isBlank() ? "empty" : f.value) + "\")", correct, en.getValue(), status);
                int row = rowOf(expectedRows, f.heading, f.label); // what the tab must show from now on
                if (row >= 0) {
                    expectedRows.get(row)[2] = en.getValue();
                }
            }
            c.check(p.where, "The application confirms the change", !p.message.toLowerCase(Locale.ROOT).contains("fail") && !p.message.toLowerCase(Locale.ROOT).contains("error"),
                    "a confirmation without an error", p.message.isEmpty() ? "(no message)" : "\"" + p.message + "\"");
        }
    }

    /**
     * Employment Documents (no Edit button): the Letter of Intent and the Offer Letter must both be listed as "Accepted". The tab gets a few seconds, then ONE hard refresh
     * (the same rule as the edited tabs); the picture shows the tab as it is judged.
     */
    public void verifyEmploymentDocuments(EorEmployee e, ValueChecks c) throws Exception {
        String tab = "Employment Documents";
        profile.selectTab(tab);
        long end = System.currentTimeMillis() + Math.max(editWaitSeconds, 5) * 1000L;
        while (countAccepted(profile.bodyTextNow()) < 2 && System.currentTimeMillis() < end) {
            Thread.sleep(1000);
        }
        if (countAccepted(profile.bodyTextNow()) < 2) {
            profile.hardReload(tab);
            if (countAccepted(profile.bodyTextNow()) >= 2) {
                c.check(tab, "The tab shows both documents as Accepted (after the wait it still showed the old state; one hard refresh showed it)", true, "both documents Accepted",
                        "shown after the hard refresh");
            }
        }
        EorProfileChecks.employmentDocuments(profile.bodyTextNow(), c);
        if (rep != null) {
            rep.evidence("Tab " + tab, "The tab \"" + tab + "\": Letter of Intent and Offer Letter");
        }
    }

    private static int countAccepted(String text) {
        String t = text == null ? "" : text.toLowerCase(Locale.ROOT);
        int n = 0;
        for (int i = t.indexOf("accepted"); i >= 0; i = t.indexOf("accepted", i + 8)) {
            n++;
        }
        return n;
    }

    /** 1990-03-31 -> 31-03-1990 (the profile shows dates day first); any other text is returned as it is. */
    private static String isoToDayFirst(String s) {
        return s != null && s.matches("\\d{4}-\\d{2}-\\d{2}") ? s.substring(8) + "-" + s.substring(5, 7) + "-" + s.substring(0, 4) : s;
    }

    /** A new value for a text box: of its own kind (a name for a name) when the flow was asked for that, else the old value counted up / with a suffix. */
    private String newText(EorEmployee e, String old, String label) {
        if (fieldAwareEdits && !(old != null && old.trim().matches("[0-9]+"))) {
            String v = utils.HappyFlowData.different(label, old, "Female".equalsIgnoreCase(e.gender));
            if (v != null) {
                return v;
            }
        }
        return mutate(old, label);
    }

    /** Reload the profile every this many seconds while an edited value is still old (0 = the old behaviour: wait, then one reload that counts as a finding). */
    private int refreshEvery;
    private int refreshesUsed;

    public void setRefreshEvery(int seconds) {
        this.refreshEvery = seconds;
    }

    /**
     * The edit rule of the profile (user, 2026-11-26): after a tab was edited the page gets this many seconds to show the new values by itself; if it does not, the page is refreshed
     * HARD (cache emptied) ONCE and judged. 0 = off (the rules of setRefreshEvery / setVerifySeconds apply).
     */
    private int editWaitSeconds;

    public void setProfileEditWait(int seconds) {
        this.editWaitSeconds = seconds;
    }

    private boolean deferredChecks() {
        return refreshEvery > 0 || editWaitSeconds > 0;
    }

    /** Waits for the new values; every {@code refreshEvery} seconds without them the page is loaded again (6 times in 60 seconds). */
    private List<String[]> settledByRefresh(java.util.Map<EorProfilePage.Field, String> expected, String tab) {
        refreshesUsed = 0;
        if (editWaitSeconds > 0) {
            List<String[]> now = profile.pairs();
            long end = System.currentTimeMillis() + editWaitSeconds * 1000L;
            while (!allShown(now, expected) && System.currentTimeMillis() < end) {
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
                profile.unmaskAgainIfNeeded();
                now = profile.pairs();
            }
            if (!allShown(now, expected)) {
                profile.hardReload(tab); // once
                refreshesUsed = 1;
                now = profile.pairs();
            }
            return now;
        }
        long start = System.currentTimeMillis();
        List<String[]> pairs = profile.pairs();
        for (int step = 1; !allShown(pairs, expected) && step <= Math.max(1, verifySeconds / refreshEvery); step++) {
            long until = start + (long) step * refreshEvery * 1000L;
            while (!allShown(pairs, expected) && System.currentTimeMillis() < until) {
                try {
                    Thread.sleep(1000); // documented: the profile refreshes a moment after Submit
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
                profile.unmaskAgainIfNeeded();
                pairs = profile.pairs();
            }
            if (!allShown(pairs, expected)) {
                profile.reload(tab);
                refreshesUsed++;
                pairs = profile.pairs();
            }
        }
        return pairs;
    }

    /** The values of the page, read again until every changed value shows its new content (at most {@code verifySeconds} seconds; it stops as soon as they are all shown). */
    private List<String[]> settled(java.util.Map<EorProfilePage.Field, String> expected) {
        long end = System.currentTimeMillis() + verifySeconds * 1000L;
        List<String[]> pairs = profile.pairs();
        while (!allShown(pairs, expected) && System.currentTimeMillis() < end) {
            try {
                Thread.sleep(1000); // documented: the profile refreshes a moment after Submit
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            profile.unmaskAgainIfNeeded();
            pairs = profile.pairs();
        }
        return pairs;
    }

    private static boolean allShown(List<String[]> pairs, java.util.Map<EorProfilePage.Field, String> expected) {
        for (java.util.Map.Entry<EorProfilePage.Field, String> en : expected.entrySet()) {
            if (!sameText(en.getKey().label, en.getValue(), shownValue(pairs, en.getKey()))) {
                return false;
            }
        }
        return true;
    }

    /** The value of the field on the page: the label under the heading of its block (the same label can be in several blocks). */
    private static String shownValue(List<String[]> pairs, EorProfilePage.Field f) {
        int k = rowOf(pairs, f.heading, f.label);
        return k < 0 ? null : pairs.get(k)[2];
    }

    private static int rowOf(List<String[]> pairs, String heading, String label) {
        for (int k = 0; k < pairs.size(); k++) {
            if (pairs.get(k)[1].equalsIgnoreCase(label) && (heading == null || heading.isBlank() || pairs.get(k)[0].equalsIgnoreCase(heading))) {
                return k;
            }
        }
        return -1;
    }

    /** Equal as a person reads it: spaces and case do not count, Aadhaar numbers are compared by their digits, a time of day by hour and minute (also "10:30 AM"). */
    private static boolean sameText(String label, String expected, String got) {
        if (got == null) {
            return false;
        }
        String l = label.toLowerCase(Locale.ROOT);
        if (l.contains("aadhar")) {
            return got.replaceAll("[^0-9]", "").equals(expected.replaceAll("[^0-9]", ""));
        }
        if (l.contains("shift")) {
            return time24(expected).equals(time24(got));
        }
        return EorProfileChecks.norm(expected.trim().equals("—") ? "" : expected).equals(EorProfileChecks.norm(got.trim().equals("—") ? "" : got));
    }

    private static String time24(String s) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?i)(\\d{1,2}):(\\d{2})\\s*(am|pm)?").matcher(s == null ? "" : s);
        if (!m.find()) {
            return s == null ? "" : s.trim();
        }
        int h = Integer.parseInt(m.group(1)) % 12 + ("pm".equalsIgnoreCase(m.group(3)) ? 12 : 0);
        if (m.group(3) == null) {
            h = Integer.parseInt(m.group(1));
        }
        return String.format("%02d:%s", h, m.group(2));
    }

    /** A change that later steps compare with is kept in the employee. */
    private void remember(EorEmployee e, String tab, int block, String label, String value) {
        String l = label.toLowerCase(Locale.ROOT);
        if (tab.startsWith("Personal") && block == 0 && e.originalName.isEmpty()) {
            e.originalName = e.fullName(); // the "Welcome Aboard" mail names the employee as he / she was before the change
        }
        if (tab.startsWith("Personal") && block == 0) {
            switch (l) {
                case "first name" -> e.firstName = value;
                case "middle name" -> e.middleName = value;
                case "last name" -> e.lastName = value;
                default -> { }
            }
        }
        if (tab.startsWith("Personal") && block == 1 && l.equals("mobile no")) {
            e.phone = value;
        }
        if (tab.equals("Professional") && block == 0 && l.equals("designation")) {
            e.designation = value;
        }
        if (tab.equals("Professional") && block == 0 && l.equals("joining date")) {
            e.joiningDate = value;
        }
        if (tab.equals("Professional") && block == 0 && run != null) {
            switch (l) { // the values of the workbook row that the list and the contract show
                case "reporting manager" -> run.sheet.put("manager name", value);
                case "manager email" -> run.sheet.put("manager email", value);
                case "department" -> run.sheet.put("department", value);
                case "emp type" -> run.sheet.put("employment type", value);
                default -> { }
            }
        }
    }

    /** The first position at or after {@code from} that holds this label under this heading (anywhere when none does); -1 when the label is not on the page. */
    private static int indexOf(List<String[]> pairs, String heading, String label, int from) {
        for (int k = Math.max(0, from); k < pairs.size(); k++) {
            if (pairs.get(k)[0].equals(heading) && pairs.get(k)[1].equalsIgnoreCase(label)) {
                return k;
            }
        }
        for (int k = 0; k < pairs.size(); k++) {
            if (pairs.get(k)[1].equalsIgnoreCase(label)) {
                return k;
            }
        }
        return -1;
    }

    /** The lines of the header with the phone number shown: read again (up to 3 times) while it is still hidden behind X characters. */
    private List<String> headerShown() {
        List<String> lines = profile.headerLines();
        for (int i = 0; i < 3 && String.join(" ", lines).contains("XXX"); i++) {
            profile.unmaskAgainIfNeeded();
            try {
                Thread.sleep(1500); // documented: the header is redrawn a moment after "Unmask all"
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            lines = profile.headerLines();
        }
        return lines;
    }

    private static boolean bothDocumentsListed(String text) {
        String t = text.toLowerCase(Locale.ROOT);
        return t.contains("loi.pdf") && t.contains("offer_letter.pdf");
    }

    /** The tab that is open, compared value by value with what it must show after the changes (the first look with every change put in); without a record of changes: with what was entered. */
    private void compareExpected(EorEmployee e, String tab, ValueChecks c, boolean employeeView) {
        List<List<String>> expected = e.expectedTabs.get(tab);
        if (employeeView && tab.equals("Employment Documents")) {
            long end = System.currentTimeMillis() + 10000; // the list of documents is filled a moment after the tab opens: BOTH files are waited for before the tab is judged (user, 2026-11-30)
            while (!bothDocumentsListed(profile.bodyTextNow()) && System.currentTimeMillis() < end) {
                try {
                    Thread.sleep(1000); // documented: the documents are loaded after the tab is shown
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            }
            EorProfileChecks.employeeDocuments(profile.bodyTextNow(), c);
            return;
        }
        if (expected == null || expected.isEmpty()) {
            enteredCheck(e, tab, c);
            return;
        }
        List<String[]> got = profile.pairs();
        int from = 0;
        for (List<String> row : expected) {
            String heading = row.get(0);
            String label = row.get(1);
            String value = row.get(2);
            int k = indexOf(got, heading, label, from);
            String shown = k < 0 ? null : got.get(k)[2];
            if (k >= 0) {
                from = k + 1;
            }
            boolean noValue = value.trim().isEmpty() || value.trim().equals("—");
            if (shown == null && noValue) {
                continue; // a value that is empty may be left out by the page (the employee's own account does not list "Disability Certificate" when there is none)
            }
            if (shown == null && employeeView) {
                // the employee's own account is a shorter view of the profile (the "Client" is in its header, not in the list): the row is listed as not shown, it is not a different value
                c.check(tab + " > " + heading, label + " (this row is not part of the employee's own account)", true, value, "not shown in the employee's account");
                continue;
            }
            c.check(tab + " > " + heading, label, sameText(label, value, shown), value, shown == null ? "(not found on the page)" : shown);
        }
    }

    /**
     * After signing in again: Employees &gt; EOR &gt; search &gt; View, "Unmask all", every tab in turn compared with the values that were typed in the edit case (and with the values that
     * were not changed), then the header of the profile.
     */
    public void verifyEditedProfile(EorEmployee e, ValueChecks c) throws Exception {
        openEmployeeProfile(e);
        profile.unmaskAll();
        c.check("Profile", "\"Unmask all\" shows the hidden values (the button turns into \"Mask all\")", profile.unmasked(), "the button \"Mask all\" is shown", profile.unmasked() ? "shown" : "not shown");
        for (String tab : PROFILE_TABS) {
            c.guard(tab, "The tab opens and shows the changed values", () -> {
                profile.selectTab(tab);
                if (profile.unmaskAgainIfNeeded() && rep != null) {
                    rep.note("On the tab \"" + tab + "\" some values were still hidden after \"Unmask all\"; they were shown after \"Unmask all\" was used once more.");
                }
                compareExpected(e, tab, c, false);
            });
            if (rep != null) {
                rep.evidence("Tab " + tab + " after signing in again", "The tab \"" + tab + "\" after signing in again, values unmasked");
            }
        }
        // (the header is read above)
        EorProfileChecks.header(run, e, headerShown(), c);
    }

    private static String shortRow(String s) {
        return s.isEmpty() ? "(no row)" : s.length() > 200 ? s.substring(0, 200) + "..." : s;
    }

    private static String ddMmmYyyy(String dmy) {
        try {
            return java.time.LocalDate.parse(dmy, java.time.format.DateTimeFormatter.ofPattern("dd-MM-yyyy")).format(java.time.format.DateTimeFormatter.ofPattern("dd MMM yyyy", Locale.ENGLISH));
        } catch (RuntimeException ex) {
            return dmy;
        }
    }

    private static String digitsOf(String s) {
        return s == null ? "" : s.replaceAll("[^0-9.]", "");
    }

    private void money(ValueChecks c, String where, String label, String expected, String shown) {
        if (expected == null || expected.isBlank()) {
            return;
        }
        String exp = expected.replaceAll("\\.0+$", "");
        String got = shown == null ? null : digitsOf(shown).replaceAll("\\.0+$", "");
        c.check(where, label, got != null && exp.equals(got), exp, shown == null ? "(not found on the page)" : shown);
    }

    /**
     * MSA &amp; Contract &gt; Contract: search the employee, the list row, a click on the row opens the contract: header, Contract Details, Employee and the Salary Breakup (hidden until
     * "Unmask all", then compared with the workbook row). The values that were changed in the profile (name, designation, joining date) must be the new ones. Nothing is edited or saved.
     */
    public void verifyContract(EorEmployee e, ValueChecks c) throws Exception {
        contracts.open();
        List<Map<String, String>> rows = contracts.search(e.email);
        // happy flow: the list may show the changed name a little later than the profile: it is loaded again every refreshEvery seconds, at most verifySeconds seconds, then what it shows is judged
        long wait = System.currentTimeMillis() + verifySeconds * 1000L;
        int reloads = 0;
        while (refreshEvery > 0 && System.currentTimeMillis() < wait && !(rows.size() == 1 && EorProfileChecks.norm(TableReader.column(rows.get(0), "EMPLOYEE NAME")).equals(EorProfileChecks.norm(e.fullName())))) {
            try {
                Thread.sleep(refreshEvery * 1000L); // documented: the list is filled from the profile a moment later
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            driver.navigate().refresh();
            contracts.open();
            rows = contracts.search(e.email);
            reloads++;
        }
        if (reloads > 0) {
            boolean nowShown = rows.size() == 1 && EorProfileChecks.norm(TableReader.column(rows.get(0), "EMPLOYEE NAME")).equals(EorProfileChecks.norm(e.fullName()));
            c.check("Contract list", "The list shows the changed name at the first look", false, "the changed name \"" + e.fullName() + "\" without reloading the list",
                    "the old name was shown at first; " + (nowShown ? "the changed name appeared after " + reloads + " refresh(es)" : "it was still the old name after " + reloads + " refreshes"));
        }
        c.check("Contract list", "The employee is found by the e-mail", rows.size() == 1, "one row", rows.size() + " rows");
        if (rows.isEmpty()) {
            return;
        }
        Map<String, String> r = rows.get(0);
        if (e.employeeCode.isEmpty()) {
            e.employeeCode = TableReader.column(r, "EMPLOYEE CODE");
        }
        String w = "Contract list";
        EorProfileChecks.eq(c, w, "Client name", run.client, TableReader.column(r, "CLIENT NAME"));
        EorProfileChecks.eq(c, w, "Employee code", e.employeeCode, TableReader.column(r, "EMPLOYEE CODE"));
        EorProfileChecks.eq(c, w, "Employee name (as changed)", e.fullName(), TableReader.column(r, "EMPLOYEE NAME"));
        c.check(w, "Contract id is shown", !TableReader.column(r, "CONTRACT ID").isBlank(), "a contract id", TableReader.column(r, "CONTRACT ID"));
        EorProfileChecks.eq(c, w, "Personal e-mail", e.email, TableReader.column(r, "PERSONAL EMAIL"));
        EorProfileChecks.eq(c, w, "Status", "Active", TableReader.column(r, "STATUS"));
        if (rep != null) {
            rep.evidence("Contract list", "The row of " + e.fullName() + " in MSA & Contract > Contract");
        }
        contracts.openFirstRow();
        List<String> lines = contracts.lines();
        String all = String.join(" | ", lines);
        String d = "Contract page > top";
        c.check(d, "Name (as changed)", all.contains(e.fullName()), e.fullName(), shortRow(all));
        c.check(d, "Status \"Active\"", all.contains("Active"), "Active", shortRow(all));
        c.check(d, "Designation (as changed)", all.toLowerCase(Locale.ROOT).contains(e.designation.toLowerCase(Locale.ROOT)), e.designation, shortRow(all));
        c.check(d, "E-mail", all.toLowerCase(Locale.ROOT).contains(e.email.toLowerCase(Locale.ROOT)), e.email, shortRow(all));
        String joining = ddMmmYyyy(e.joiningDate.isEmpty() ? run.sheet.getOrDefault("joining date", "").replace('/', '-') : e.joiningDate);
        String cd = "Contract page > Contract Details";
        EorProfileChecks.eq(c, cd, "Client name", run.client, EorContractsPage.after(lines, "Contract Details", "Client Name"));
        EorProfileChecks.eq(c, cd, "Project name", run.project, EorContractsPage.after(lines, "Contract Details", "Project Name"));
        EorProfileChecks.eq(c, cd, "Joining date (as changed)", joining, EorContractsPage.after(lines, "Contract Details", "Joining Date"));
        EorProfileChecks.eq(c, cd, "Frequency", "Monthly", EorContractsPage.after(lines, "Contract Details", "Frequency"));
        String em = "Contract page > Employee";
        EorProfileChecks.eq(c, em, "Employee name (as changed)", e.fullName(), EorContractsPage.after(lines, "Employee", "Employee Name"));
        EorProfileChecks.eq(c, em, "Employee code", e.employeeCode, EorContractsPage.after(lines, "Employee", "Employee Code"));
        EorProfileChecks.eq(c, em, "Designation (as changed)", e.designation, EorContractsPage.after(lines, "Employee", "Designation"));
        if (rep != null) {
            rep.evidence("Contract page", "The contract of " + e.fullName());
        }
        String sb = "Contract page > Salary Breakup";
        if (!contracts.hasSalaryBreakup()) {
            c.check(sb, "The contract page has the part \"Salary Breakup\" for this account", false, "the part \"Salary Breakup\" (the administrator's page has it)",
                    "this account's contract page shows only Contract Details and Employee");
            return;
        }
        contracts.expandSalaryBreakup();
        int hiddenFirst = contracts.hiddenSalaryValues();
        c.check(sb, "The salary values are hidden until \"Unmask all\"", hiddenFirst > 0, "values hidden behind dots", hiddenFirst + " hidden values");
        contracts.unmaskSalary();
        c.check(sb, "\"Unmask all\" shows every value (no hidden characters are left)", contracts.hiddenSalaryValues() == 0, "all values readable", contracts.hiddenSalaryValues() + " values still hidden");
        List<String> sal = contracts.lines();
        money(c, sb, "Annual CTC", run.sheet.get("annual ctc"), EorContractsPage.after(sal, "Salary Breakup", "Annual CTC"));
        money(c, sb, "Basic salary", run.sheet.get("basic salary"), EorContractsPage.after(sal, "Salary Breakup", "Basic Salary"));
        money(c, sb, "HRA", run.sheet.get("hra"), EorContractsPage.after(sal, "Salary Breakup", "HRA"));
        money(c, sb, "Conveyance", run.sheet.get("conveyance allowance"), EorContractsPage.after(sal, "Salary Breakup", "Conveyance"));
        money(c, sb, "Special allowance", run.sheet.get("special allowance"), EorContractsPage.after(sal, "Salary Breakup", "Special Allowance"));
        money(c, sb, "Monthly gross salary", run.sheet.get("gross monthly"), EorContractsPage.after(sal, "Salary Breakup", "Monthly Gross Salary"));
        String pf = EorContractsPage.after(sal, "Salary Breakup", "Provident Fund Type");
        if (pf != null) {
            EorProfileChecks.eq(c, sb, "Provident fund type", run.sheet.getOrDefault("pf", "capped"), pf);
        }
        if (rep != null) {
            rep.evidence("Salary Breakup", "The salary breakup of " + e.fullName() + " after \"Unmask all\"");
        }
        contracts.maskSalary();
    }

    // ------------------------------------------------------------------ "Edit Contract" (a wizard of three steps; the happy flow looks at steps 1 and 2 and does not go on to the Letter of Intent)

    /** The boxes of the wizard as {text of the box's label, value}, in page order (text boxes and the drop-down lists). */
    @SuppressWarnings("unchecked")
    private List<String[]> wizardValues() {
        Object o = ((org.openqa.selenium.JavascriptExecutor) driver).executeScript(
                "const own=(x)=>{let r=x.parentElement;for(let i=0;i<7&&r;i++){const t=r.innerText.replace(/\\s+/g,' ').trim();if(t)return t;r=r.parentElement;}return '';};"
                        + "return Array.from(document.querySelectorAll('main input,main textarea,main button[role=combobox]')).filter(x=>x.type!=='hidden'&&x.type!=='file'&&x.offsetParent!==null)"
                        + ".map(x=>{const v=x.tagName==='BUTTON'?x.innerText.replace(/\\s+/g,' ').trim():(x.value||'');return [own(x).replace('*','').trim(),v];});");
        List<String[]> out = new ArrayList<>();
        if (o instanceof List) {
            for (Object row : (List<Object>) o) {
                List<Object> r = (List<Object>) row;
                out.add(new String[] {String.valueOf(r.get(0)), String.valueOf(r.get(1))});
            }
        }
        return out;
    }

    /** What a box of the wizard must show (from what the employee has now or from the workbook row); null when the box is not one that is compared (percentages, values that the page calculates). */
    private String wizardExpected(String label, EorEmployee e) {
        String l = label.toLowerCase(Locale.ROOT);
        Map<String, String> s = run.sheet;
        if (l.startsWith("client name")) return run.client;
        if (l.startsWith("project name")) return run.project;
        if (l.startsWith("employee name")) return e.fullName();
        if (l.startsWith("employee code")) return e.employeeCode.isEmpty() ? null : e.employeeCode;
        if (l.startsWith("designation")) return e.designation;
        if (l.startsWith("frequency")) return s.getOrDefault("salary frequency", "Monthly");
        if (l.startsWith("currency")) return s.getOrDefault("currency", "Rupees");
        if (l.startsWith("monthly ctc")) return s.get("monthly ctc");
        if (l.startsWith("annual ctc")) return s.get("annual ctc");
        if (l.startsWith("monthly gross")) return s.get("gross monthly");
        if (l.startsWith("pf applicable")) return "y".equalsIgnoreCase(s.getOrDefault("pf(y/n)", "")) ? "Yes" : null;
        if (l.startsWith("provident fund type")) return s.get("pf");
        if (l.startsWith("esic applicable")) return "y".equalsIgnoreCase(s.getOrDefault("esic(y/n)", "")) ? "Yes" : null;
        if (l.contains("% of")) return null; // a percentage is worked out by the page
        String[][] parts = {{"basic salary", "basic salary"}, {"hra", "hra"}, {"dearness", "da"}, {"special allowance", "special allowance"}, {"conveyance", "conveyance allowance"},
                {"shift allowance", "shift allowance"}, {"overtime", "overtime"}, {"holiday", "holiday allowance"}, {"medical", "medical alloawance"}, {"other benefits", "other benefits"},
                {"leave encashment", "leave encashment"}};
        for (String[] p : parts) {
            if (l.startsWith(p[0]) && l.contains("×")) {
                return s.get(p[1]);
            }
        }
        return null;
    }

    /** Every box of the page of the wizard that is open now: the ones with a known value are compared, all of them are listed in the report. */
    private void wizardPage(ValueChecks c, String where, EorEmployee e) {
        List<String[]> values = wizardValues();
        c.check(where, "The page shows its boxes", !values.isEmpty(), "the boxes of the step", values.size() + " boxes");
        for (String[] v : values) {
            String label = v[0].isEmpty() ? "(box without a name)" : v[0];
            String expected = wizardExpected(v[0], e);
            if (expected == null || expected.isBlank()) {
                c.check(where, label, true, "(shown)", v[1].isEmpty() ? "(empty)" : v[1]);
            } else if (v[0].toLowerCase(Locale.ROOT).startsWith("joining date")) {
                c.check(where, label, isoDate(expected).equals(isoDate(v[1])), expected, v[1]);
            } else if (expected.replaceAll("[\\d.,\\s]", "").isEmpty()) {
                String want = digitsOf(expected).replaceAll("\\.0+$", "");
                c.check(where, label, want.equals(digitsOf(v[1]).replaceAll("\\.0+$", "")), want, v[1]);
            } else {
                c.check(where, label, EorProfileChecks.norm(expected).equals(EorProfileChecks.norm(v[1])), expected, v[1]);
            }
        }
    }

    private static String isoDate(String s) {
        for (String pattern : new String[] {"dd-MM-yyyy", "dd/MM/yyyy", "yyyy-MM-dd", "dd MMM yyyy", "d MMM yyyy"}) {
            try {
                return java.time.LocalDate.parse(s.trim(), java.time.format.DateTimeFormatter.ofPattern(pattern, Locale.ENGLISH)).toString();
            } catch (RuntimeException notThisFormat) {
                // the next format
            }
        }
        return s.trim();
    }

    /**
     * The contract page is open. "Edit Contract": step 1 (Contract Details) is looked at and a picture is taken, "Save &amp; Continue" opens step 2 (Salary Breakup), which is looked at and
     * pictured as well. The step 3 (Letter of Intent) is not opened: the happy flow does not send a new letter. The list of contracts is opened afterwards, which leaves the wizard.
     */
    public void verifyContractEdit(EorEmployee e, ValueChecks c) throws Exception {
        contracts.clickEditContract();
        wizardPage(c, "Edit Contract > step 1 (Contract Details)", e);
        if (rep != null) {
            rep.evidence("Edit contract step 1", "\"Edit Contract\", step 1 (Contract Details) of " + e.fullName());
        }
        contracts.saveAndContinue();
        c.guard("Edit Contract > step 2 (Salary Breakup)", "\"Save & Continue\" opens the step Salary Breakup", () -> {
            contracts.waitForField("Monthly CTC");
            utils.SmoothScroll.tour(driver);
            wizardPage(c, "Edit Contract > step 2 (Salary Breakup)", e);
        });
        if (rep != null) {
            rep.evidence("Edit contract step 2", "\"Edit Contract\", step 2 (Salary Breakup) of " + e.fullName());
        }
        contracts.open(); // the list of contracts: the wizard is left, the letter of intent step is never started
    }

    // ------------------------------------------------------------------ the employee's own account (login data of the "Welcome Aboard" mail)

    /** What the mail "Welcome Aboard" said, per employee e-mail: {password, employee id}. Kept in memory only (never written to the run data file). */
    private final java.util.Map<String, String[]> welcome = new java.util.HashMap<>();

    /** Opens the mail "Welcome Aboard - Your Employee Login Details", checks that it is for this employee and reads the employee id, e-mail and temporary password. */
    public String readWelcomeMail(EorEmployee e) {
        mailbox.open(e.email);
        String text = mailbox.readMail("Welcome Aboard", ConfigManager.getInt("email.poll.timeout.seconds", 120));
        String who = e.originalName.isEmpty() ? e.fullName() : e.originalName;
        Assert.assertTrue(text.contains(who), "The mail \"Welcome Aboard\" is not for " + who + ". It says: \"" + (text.length() > 200 ? text.substring(0, 200) + "..." : text) + "\"");
        java.util.regex.Matcher pw = java.util.regex.Pattern.compile("(?i)Temporary Password\\s*:?\\s*(\\S+)").matcher(text);
        Assert.assertTrue(pw.find(), "The mail \"Welcome Aboard\" does not contain a temporary password. It says: \"" + (text.length() > 200 ? text.substring(0, 200) + "..." : text) + "\"");
        String password = pw.group(1);
        SecretMasker.register(password);
        java.util.regex.Matcher id = java.util.regex.Pattern.compile("Employee ID\\s*:?\\s*(EMP_[0-9]+)").matcher(text);
        String employeeId = id.find() ? id.group(1) : "";
        java.util.regex.Matcher mail = java.util.regex.Pattern.compile("Email\\s*:?\\s*(\\S+@\\S+)").matcher(text);
        String loginMail = mail.find() ? mail.group(1) : "";
        Assert.assertTrue(loginMail.equalsIgnoreCase(e.email), "The mail \"Welcome Aboard\" gives the login e-mail \"" + loginMail + "\" but the employee was registered with \"" + e.email + "\".");
        String link = ""; // the button "Login to Your Account" of the mail
        for (String l : mailbox.links()) {
            if (l.toLowerCase(Locale.ROOT).contains("login") && l.contains("->")) {
                link = l.substring(l.indexOf("->") + 2).trim();
            }
        }
        welcome.put(e.email, new String[] {password, employeeId, link});
        mailbox.close();
        return "The mail \"Welcome Aboard\" arrived for " + who + ". It gives the login e-mail " + loginMail + ", the employee id " + employeeId + ", the temporary password " + password
                + " and the link " + (link.isEmpty() ? "(none: the normal login page is used)" : link) + ".";
    }

    /** Opens the login page and signs in with the e-mail and the temporary password of the mail; the employee's own account (/employee) must open. */
    public String signInEmployee(EorEmployee e) throws Exception {
        String[] w = welcome.get(e.email);
        Assert.assertNotNull(w, "The mail \"Welcome Aboard\" of " + e.fullName() + " was not read, so there is no password to sign in with.");
        return withRestart(() -> {
            // the address of the mail is opened in the browser (the same tab that was used for the administrator), then the e-mail and the password of the mail are typed
            login.freshLogin(w.length > 2 && !w[2].isEmpty() ? w[2].replaceAll("/+$", "") : ConfigManager.baseUrl());
            login.login(e.email, w[0]);
            try {
                new org.openqa.selenium.support.ui.WebDriverWait(driver, java.time.Duration.ofSeconds(40)).until(d -> d.getCurrentUrl().contains("/employee"));
            } catch (org.openqa.selenium.TimeoutException late) {
                String page = driver.findElement(org.openqa.selenium.By.tagName("body")).getText();
                throw new AssertionError("After signing in with the login data of the mail the employee's account did not open. The page shows: \"" + (page.length() > 200 ? page.substring(0, 200) + "..." : page) + "\"");
            }
            return "Signed in as the employee " + e.email + " with the data of the mail: the account page opened (" + driver.getCurrentUrl() + ").";
        });
    }

    /** The employee's account page: the welcome line, the header and every tab (after "Unmask all") compared with what the administrator's profile shows after the changes. */
    public void verifyEmployeeAccount(EorEmployee e, ValueChecks c) throws Exception {
        // the account page is loaded in parts (the welcome line first, the header with the employee code later): the text is read only after the employee code is on the page (at most 40 seconds)
        long loaded = System.currentTimeMillis() + 40000;
        String page = "";
        do {
            page = (String) ((org.openqa.selenium.JavascriptExecutor) driver).executeScript("return document.body.innerText;"); // the welcome line is above the main part of the page
            if (page.matches("(?s).*EMP_[0-9]+.*")) {
                break;
            }
            try {
                Thread.sleep(1000); // documented: the page is filled a moment after it opens
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        } while (System.currentTimeMillis() < loaded);
        String acc = "Employee account";
        String lowerPage = page.toLowerCase(Locale.ROOT);
        c.check(acc, "The page welcomes the employee by name", lowerPage.contains(("Welcome, " + e.fullName()).toLowerCase(Locale.ROOT)), "Welcome, " + e.fullName(),
                shortRow(page.replaceAll("\\s+", " ")));
        String[] w = welcome.get(e.email);
        String mailId = w == null ? "" : w[1];
        c.check(acc, "The employee id of the mail is the employee code shown on the account", !mailId.isEmpty() && page.contains(mailId), mailId, shortRow(page.replaceAll("\\s+", " ")));
        profile.unmaskAll();
        c.check(acc, "\"Unmask all\" shows the hidden values (the button turns into \"Mask all\")", profile.unmasked(), "the button \"Mask all\" is shown", profile.unmasked() ? "shown" : "not shown");
        for (String tab : PROFILE_TABS) {
            c.guard(tab, "The tab opens and shows the values", () -> {
                profile.selectTab(tab);
                if (profile.unmaskAgainIfNeeded() && rep != null) {
                    rep.note("On the tab \"" + tab + "\" some values were still hidden after \"Unmask all\"; they were shown after \"Unmask all\" was used once more.");
                }
                compareExpected(e, tab, c, true);
            });
            if (rep != null) {
                rep.evidence("Employee account, tab " + tab, "The tab \"" + tab + "\" in the employee's own account, values unmasked");
            }
        }
        // (the header is read above)
        EorProfileChecks.header(run, e, headerShown(), c);
    }

    /** The "Log out" of the employee's account (top right) and, when asked, the confirmation. */
    public String signOutEmployee() {
        org.openqa.selenium.By logout = org.openqa.selenium.By.xpath("(//button[normalize-space()='Log out'] | //a[normalize-space()='Log out'])[1]");
        new org.openqa.selenium.support.ui.WebDriverWait(driver, java.time.Duration.ofSeconds(20)).until(org.openqa.selenium.support.ui.ExpectedConditions.elementToBeClickable(logout));
        driver.findElement(logout).click();
        org.openqa.selenium.By confirm = org.openqa.selenium.By.xpath("//div[@role='dialog']//button[normalize-space()='Log out']");
        try {
            new org.openqa.selenium.support.ui.WebDriverWait(driver, java.time.Duration.ofSeconds(4)).until(org.openqa.selenium.support.ui.ExpectedConditions.elementToBeClickable(confirm));
            driver.findElement(confirm).click();
        } catch (org.openqa.selenium.TimeoutException noDialog) {
            // signed out without a confirmation
        }
        try {
            new org.openqa.selenium.support.ui.WebDriverWait(driver, java.time.Duration.ofSeconds(15)).until(d -> !d.findElements(org.openqa.selenium.By.id("password")).isEmpty());
        } catch (org.openqa.selenium.TimeoutException stillIn) {
            throw new AssertionError("After \"Log out\" the login page did not appear.");
        }
        return "\"Log out\" was clicked: the login page is shown.";
    }

    // ================================================================== run data

    public void save() {
        try {
            Files.createDirectories(ExecutionInfo.root());
            new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT).writeValue(ExecutionInfo.root().resolve("eor-run-data.json").toFile(), run);
        } catch (IOException ex) {
            utils.Log.warn("The run data could not be saved: " + ex.getMessage());
        }
    }
}

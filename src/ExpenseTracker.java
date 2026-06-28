import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.time.Month;
import java.time.format.TextStyle;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * A command-line expense tracker.
 *
 * Commands:
 *   add      --description D --amount A [--category C] [--date YYYY-MM-DD]
 *   update   --id N [--description D] [--amount A] [--category C] [--date YYYY-MM-DD]
 *   delete   --id N
 *   list     [--month M] [--category C]
 *   summary  [--month M] [--category C]
 *   budget   --month M [--year Y] [--amount A]   (sets a budget when --amount is given, otherwise shows it)
 *   export   [--output FILE]
 *   help
 *
 * Data is stored as JSON in {@code expenses.json} next to the program
 * (overridable with -Dtracker.home).
 */
public class ExpenseTracker {

    /** Thrown for any user-facing error; the message is printed without a stack trace. */
    private static final class UserError extends RuntimeException {
        UserError(String message) {
            super(message);
        }
    }

    private record Expense(int id, String date, String description, BigDecimal amount, String category) {}

    private static final class Store {
        int lastId;
        final List<Expense> expenses = new ArrayList<>();
        final Map<String, BigDecimal> budgets = new LinkedHashMap<>();
    }

    private static final String DATA_FILE_NAME = "expenses.json";
    private static final int MONEY_SCALE = 2;
    /** Sanity cap on a single amount; keeps output/exports bounded and rejects pathological input. */
    private static final BigDecimal MAX_AMOUNT = new BigDecimal("1000000000000"); // 1 trillion
    private static final BigDecimal MAX_ID = BigDecimal.valueOf(Integer.MAX_VALUE);

    public static void main(String[] args) {
        try {
            run(args);
        } catch (UserError e) {
            System.err.println("Error: " + e.getMessage());
            System.exit(1);
        } catch (Exception e) {
            System.err.println("Unexpected error: " + e.getMessage());
            System.exit(1);
        }
    }

    private static void run(String[] args) {
        if (args.length == 0) {
            printUsage();
            return;
        }
        String command = args[0].toLowerCase(Locale.ROOT);
        Map<String, String> flags = parseFlags(args, 1);
        switch (command) {
            case "add" -> cmdAdd(flags);
            case "update" -> cmdUpdate(flags);
            case "delete" -> cmdDelete(flags);
            case "list" -> cmdList(flags);
            case "summary" -> cmdSummary(flags);
            case "budget" -> cmdBudget(flags);
            case "export" -> cmdExport(flags);
            case "help", "-h", "--help" -> printUsage();
            default -> throw new UserError("Unknown command '" + command
                    + "'. Run 'expense-tracker help' for usage.");
        }
    }

    // ---- Commands ----

    private static void cmdAdd(Map<String, String> flags) {
        String description = require(flags, "description");
        BigDecimal amount = parsePositiveAmount(require(flags, "amount"));
        String category = flags.getOrDefault("category", "").trim();
        String date = resolveDate(flags);

        Store store = load();
        int id = ++store.lastId;
        store.expenses.add(new Expense(id, date, description, amount, category));
        save(store);

        System.out.println("Expense added successfully (ID: " + id + ")");
        warnIfOverBudget(store, date);
    }

    private static void cmdUpdate(Map<String, String> flags) {
        int id = parseId(require(flags, "id"));
        Store store = load();
        int idx = indexOf(store, id);
        if (idx < 0) {
            throw new UserError("Expense with ID " + id + " not found.");
        }
        Expense cur = store.expenses.get(idx);

        String description = cur.description();
        BigDecimal amount = cur.amount();
        String category = cur.category();
        String date = cur.date();
        boolean changed = false;

        if (flags.containsKey("description")) {
            description = flags.get("description");
            if (description.isBlank()) {
                throw new UserError("Description cannot be empty.");
            }
            changed = true;
        }
        if (flags.containsKey("amount")) {
            amount = parsePositiveAmount(flags.get("amount"));
            changed = true;
        }
        if (flags.containsKey("category")) {
            category = flags.get("category").trim();
            changed = true;
        }
        if (flags.containsKey("date")) {
            date = resolveDate(flags);
            changed = true;
        }
        if (!changed) {
            throw new UserError("Nothing to update. Provide --description, --amount, --category, and/or --date.");
        }

        store.expenses.set(idx, new Expense(cur.id(), date, description, amount, category));
        save(store);
        System.out.println("Expense updated successfully (ID: " + id + ")");
        warnIfOverBudget(store, date);
    }

    private static void cmdDelete(Map<String, String> flags) {
        int id = parseId(require(flags, "id"));
        Store store = load();
        int idx = indexOf(store, id);
        if (idx < 0) {
            throw new UserError("Expense with ID " + id + " not found.");
        }
        store.expenses.remove(idx);
        save(store);
        System.out.println("Expense deleted successfully");
    }

    private static void cmdList(Map<String, String> flags) {
        Store store = load();
        Integer month = optMonth(flags);
        String category = flags.get("category");
        List<Expense> rows = filter(store, month, category);
        if (rows.isEmpty()) {
            System.out.println("No expenses found.");
            return;
        }
        printTable(rows);
    }

    private static void cmdSummary(Map<String, String> flags) {
        Store store = load();
        Integer month = optMonth(flags);
        String category = flags.get("category");
        boolean hasCategory = category != null && !category.isBlank();

        BigDecimal total = BigDecimal.ZERO;
        for (Expense e : filter(store, month, category)) {
            total = total.add(e.amount());
        }

        String label;
        if (month != null && hasCategory) {
            label = "Total expenses for " + monthName(month) + " (" + category.trim() + ")";
        } else if (month != null) {
            label = "Total expenses for " + monthName(month);
        } else if (hasCategory) {
            label = "Total expenses for " + category.trim();
        } else {
            label = "Total expenses";
        }
        System.out.println(label + ": " + money(total));
    }

    private static void cmdBudget(Map<String, String> flags) {
        Store store = load();
        Integer month = optMonth(flags);

        if (flags.containsKey("amount")) {
            if (month == null) {
                throw new UserError("Please specify --month to set a budget.");
            }
            BigDecimal amount = parsePositiveAmount(flags.get("amount"));
            int year = optYear(flags);
            store.budgets.put(monthKey(year, month), amount);
            save(store);
            System.out.println("Budget for " + monthName(month) + " " + year + " set to " + money(amount) + ".");
            return;
        }

        if (month != null) {
            printBudgetLine(store, optYear(flags), month);
        } else if (store.budgets.isEmpty()) {
            System.out.println("No budgets set.");
        } else {
            for (String key : store.budgets.keySet()) {
                String[] parts = key.split("-");
                printBudgetLine(store, Integer.parseInt(parts[0]), Integer.parseInt(parts[1]));
            }
        }
    }

    private static void cmdExport(Map<String, String> flags) {
        Store store = load();
        String output = flags.getOrDefault("output", "expenses.csv");
        Path target = Path.of(output).isAbsolute() ? Path.of(output) : homeDir().resolve(output);

        StringBuilder sb = new StringBuilder();
        sb.append("ID,Date,Description,Amount,Category\n");
        for (Expense e : store.expenses) {
            sb.append(e.id()).append(',')
                    .append(csv(e.date())).append(',')
                    .append(csv(e.description())).append(',')
                    .append(e.amount().toPlainString()).append(',')
                    .append(csv(e.category())).append('\n');
        }
        try {
            if (target.getParent() != null) {
                Files.createDirectories(target.getParent());
            }
            Files.writeString(target, sb.toString(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UserError("Could not write CSV file: " + e.getMessage());
        }
        System.out.println("Exported " + store.expenses.size() + " expense(s) to " + target);
    }

    private static void printUsage() {
        System.out.println("""
                Expense Tracker - manage your expenses from the command line.

                Usage:
                  expense-tracker add --description "Lunch" --amount 20 [--category Food] [--date YYYY-MM-DD]
                  expense-tracker update --id 1 [--description ...] [--amount ...] [--category ...] [--date ...]
                  expense-tracker delete --id 1
                  expense-tracker list [--month 8] [--category Food]
                  expense-tracker summary [--month 8] [--category Food]
                  expense-tracker budget --month 8 [--year 2024] [--amount 100]
                  expense-tracker export [--output expenses.csv]
                  expense-tracker help

                Notes:
                  - Amounts must be greater than 0.
                  - --month filters to the given month of the current year (unless --year is given for budgets).
                  - Set a monthly budget to get a warning when that month's spending exceeds it.""");
    }

    // ---- Filtering / rendering ----

    private static List<Expense> filter(Store store, Integer month, String category) {
        int year = LocalDate.now().getYear();
        boolean hasCategory = category != null && !category.isBlank();
        List<Expense> out = new ArrayList<>();
        for (Expense e : store.expenses) {
            if (month != null && !inMonth(e, year, month)) {
                continue;
            }
            if (hasCategory && !e.category().equalsIgnoreCase(category.trim())) {
                continue;
            }
            out.add(e);
        }
        return out;
    }

    private static void printTable(List<Expense> rows) {
        boolean showCat = rows.stream().anyMatch(e -> !e.category().isBlank());
        List<String[]> table = new ArrayList<>();
        table.add(showCat
                ? new String[]{"ID", "Date", "Description", "Amount", "Category"}
                : new String[]{"ID", "Date", "Description", "Amount"});
        for (Expense e : rows) {
            String amount = money(e.amount());
            table.add(showCat
                    ? new String[]{String.valueOf(e.id()), e.date(), e.description(), amount, e.category()}
                    : new String[]{String.valueOf(e.id()), e.date(), e.description(), amount});
        }

        int cols = table.get(0).length;
        int[] widths = new int[cols];
        for (String[] row : table) {
            for (int c = 0; c < cols; c++) {
                widths[c] = Math.max(widths[c], row[c].length());
            }
        }

        StringBuilder sb = new StringBuilder();
        for (String[] row : table) {
            StringBuilder line = new StringBuilder();
            for (int c = 0; c < cols; c++) {
                if (c < cols - 1) {
                    line.append(pad(row[c], widths[c])).append("  ");
                } else {
                    line.append(row[c]);
                }
            }
            // Strip trailing spaces (e.g. when the last column is an empty category).
            sb.append(line.toString().stripTrailing()).append('\n');
        }
        System.out.print(sb);
    }

    private static void printBudgetLine(Store store, int year, int month) {
        BigDecimal budget = store.budgets.get(monthKey(year, month));
        if (budget == null) {
            System.out.println("No budget set for " + monthName(month) + " " + year + ".");
            return;
        }
        BigDecimal spent = totalForMonth(store, year, month);
        BigDecimal remaining = budget.subtract(spent);
        String status = remaining.signum() < 0
                ? "over by " + money(remaining.abs())
                : money(remaining) + " remaining";
        System.out.println("Budget for " + monthName(month) + " " + year + ": " + money(budget)
                + " (spent " + money(spent) + ", " + status + ")");
    }

    private static void warnIfOverBudget(Store store, String date) {
        LocalDate d = parseDateSafe(date);
        if (d == null) {
            return;
        }
        BigDecimal budget = store.budgets.get(monthKey(d.getYear(), d.getMonthValue()));
        if (budget == null) {
            return;
        }
        BigDecimal spent = totalForMonth(store, d.getYear(), d.getMonthValue());
        if (spent.compareTo(budget) > 0) {
            System.out.println("Warning: You have exceeded your " + monthName(d.getMonthValue())
                    + " budget — spent " + money(spent) + " of " + money(budget) + ".");
        }
    }

    // ---- Persistence ----

    private static Store load() {
        Store store = new Store();
        Path dataFile = dataFile();
        if (!Files.isReadable(dataFile)) {
            return store;
        }
        String text;
        try {
            text = Files.readString(dataFile, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UserError("Could not read data file: " + e.getMessage());
        }
        if (text.isBlank()) {
            return store;
        }

        Object root;
        try {
            root = Json.parse(text);
        } catch (RuntimeException e) {
            throw corrupt(dataFile, e.getMessage());
        }
        if (!(root instanceof Map<?, ?> map)) {
            throw corrupt(dataFile, "the top level is not a JSON object");
        }

        if (map.get("expenses") instanceof List<?> list) {
            for (Object o : list) {
                if (!(o instanceof Map<?, ?> m)) {
                    throw corrupt(dataFile, "an expense entry is not an object");
                }
                int id = toInt(m.get("id"), dataFile);
                if (id < 0) {
                    throw corrupt(dataFile, "an expense has a negative id");
                }
                String date = requireString(m.get("date"), "date", dataFile);
                String description = requireString(m.get("description"), "description", dataFile);
                BigDecimal amount = normalizeAmount(toBig(m.get("amount"), dataFile), "Amount");
                Object cat = m.get("category");
                String category = (cat == null) ? "" : String.valueOf(cat);
                store.expenses.add(new Expense(id, date, description, amount, category));
            }
        }

        Object last = map.get("lastId");
        store.lastId = (last != null)
                ? toInt(last, dataFile)
                : store.expenses.stream().mapToInt(Expense::id).max().orElse(0);

        if (map.get("budgets") instanceof Map<?, ?> bm) {
            for (Map.Entry<?, ?> e : bm.entrySet()) {
                String key = String.valueOf(e.getKey());
                if (!isMonthKey(key)) {
                    throw corrupt(dataFile, "invalid budget key '" + key + "' (expected YYYY-MM)");
                }
                store.budgets.put(key, normalizeAmount(toBig(e.getValue(), dataFile), "Budget"));
            }
        }
        return store;
    }

    private static UserError corrupt(Path dataFile, String detail) {
        return new UserError("Data file is corrupted (" + detail + "). "
                + "Fix or remove " + dataFile + " and try again.");
    }

    private static String requireString(Object o, String field, Path dataFile) {
        if (o instanceof String s) {
            return s;
        }
        throw corrupt(dataFile, "an expense is missing a valid '" + field + "'");
    }

    /** True for keys shaped exactly like YYYY-MM (4 digits, dash, 2 digits, month 01-12). */
    private static boolean isMonthKey(String key) {
        if (key.length() != 7 || key.charAt(4) != '-') {
            return false;
        }
        for (int i = 0; i < 7; i++) {
            if (i == 4) {
                continue;
            }
            if (!Character.isDigit(key.charAt(i))) {
                return false;
            }
        }
        int month = (key.charAt(5) - '0') * 10 + (key.charAt(6) - '0');
        return month >= 1 && month <= 12;
    }

    private static void save(Store store) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("lastId", BigDecimal.valueOf(store.lastId));

        List<Object> expenses = new ArrayList<>();
        for (Expense e : store.expenses) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", BigDecimal.valueOf(e.id()));
            m.put("date", e.date());
            m.put("description", e.description());
            m.put("amount", e.amount());
            m.put("category", e.category());
            expenses.add(m);
        }
        root.put("expenses", expenses);

        Map<String, Object> budgets = new LinkedHashMap<>();
        budgets.putAll(store.budgets);
        root.put("budgets", budgets);

        Path dataFile = dataFile();
        try {
            if (dataFile.getParent() != null) {
                Files.createDirectories(dataFile.getParent());
            }
            // Write to a temp file in the same directory, then move it into place so the
            // live data file is never left half-written if the process dies mid-write.
            Path tmp = dataFile.resolveSibling(DATA_FILE_NAME + ".tmp");
            Files.writeString(tmp, Json.write(root), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, dataFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, dataFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new UserError("Could not save data file: " + e.getMessage());
        }
    }

    // ---- Argument parsing & validation ----

    private static Map<String, String> parseFlags(String[] args, int from) {
        Map<String, String> flags = new LinkedHashMap<>();
        for (int i = from; i < args.length; i++) {
            String a = args[i];
            if (!a.startsWith("--")) {
                throw new UserError("Unexpected argument '" + a + "'. Options must look like --name value.");
            }
            String key = a.substring(2);
            String value;
            int eq = key.indexOf('=');
            if (eq >= 0) {
                value = key.substring(eq + 1);
                key = key.substring(0, eq);
            } else if (i + 1 < args.length && !args[i + 1].startsWith("--")) {
                value = args[++i];
            } else {
                value = "";
            }
            if (key.isEmpty()) {
                continue;
            }
            flags.put(key.toLowerCase(Locale.ROOT), value);
        }
        return flags;
    }

    private static String require(Map<String, String> flags, String key) {
        String v = flags.get(key);
        if (v == null || v.isBlank()) {
            throw new UserError("Missing required option --" + key + ".");
        }
        return v;
    }

    private static BigDecimal parsePositiveAmount(String s) {
        BigDecimal amount;
        try {
            amount = new BigDecimal(s.trim());
        } catch (NumberFormatException e) {
            throw new UserError("Invalid amount '" + s + "'. Provide a number, e.g. 20 or 19.99.");
        }
        return normalizeAmount(amount, "Amount");
    }

    /** Validates an amount is positive and within bounds, and normalizes it to a fixed money scale. */
    private static BigDecimal normalizeAmount(BigDecimal amount, String label) {
        if (amount.signum() <= 0) {
            throw new UserError(label + " must be greater than 0.");
        }
        // compareTo is cheap even for huge magnitudes (no digit expansion), so this is safe.
        if (amount.compareTo(MAX_AMOUNT) > 0) {
            throw new UserError(label + " is too large (maximum is " + MAX_AMOUNT.toPlainString() + ").");
        }
        return amount.setScale(MONEY_SCALE, RoundingMode.HALF_UP);
    }

    private static int parseId(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            throw new UserError("Invalid id '" + s + "'. Provide a whole number.");
        }
    }

    private static Integer optMonth(Map<String, String> flags) {
        String m = flags.get("month");
        if (m == null) {
            return null;
        }
        int month;
        try {
            month = Integer.parseInt(m.trim());
        } catch (NumberFormatException e) {
            throw new UserError("Invalid month '" + m + "'. Use a number from 1 to 12.");
        }
        if (month < 1 || month > 12) {
            throw new UserError("Month must be between 1 and 12.");
        }
        return month;
    }

    private static int optYear(Map<String, String> flags) {
        String y = flags.get("year");
        if (y == null) {
            return LocalDate.now().getYear();
        }
        try {
            return Integer.parseInt(y.trim());
        } catch (NumberFormatException e) {
            throw new UserError("Invalid year '" + y + "'.");
        }
    }

    private static String resolveDate(Map<String, String> flags) {
        String d = flags.get("date");
        if (d == null || d.isBlank()) {
            return LocalDate.now().toString();
        }
        try {
            return LocalDate.parse(d.trim()).toString();
        } catch (Exception e) {
            throw new UserError("Invalid date '" + d + "'. Use the format YYYY-MM-DD.");
        }
    }

    // ---- Small helpers ----

    private static int indexOf(Store store, int id) {
        for (int i = 0; i < store.expenses.size(); i++) {
            if (store.expenses.get(i).id() == id) {
                return i;
            }
        }
        return -1;
    }

    private static BigDecimal totalForMonth(Store store, int year, int month) {
        BigDecimal total = BigDecimal.ZERO;
        for (Expense e : store.expenses) {
            if (inMonth(e, year, month)) {
                total = total.add(e.amount());
            }
        }
        return total;
    }

    /** True when the expense's date falls in the given year and month. */
    private static boolean inMonth(Expense e, int year, int month) {
        LocalDate d = parseDateSafe(e.date());
        return d != null && d.getYear() == year && d.getMonthValue() == month;
    }

    private static String money(BigDecimal amount) {
        BigDecimal scaled = amount.setScale(MONEY_SCALE, RoundingMode.HALF_UP);
        // Show whole-dollar amounts without cents (e.g. $20, matching the spec sample),
        // but always show two decimals when there is a fractional part (e.g. $10.50).
        if (scaled.remainder(BigDecimal.ONE).signum() == 0) {
            return "$" + scaled.setScale(0, RoundingMode.HALF_UP).toPlainString();
        }
        return "$" + scaled.toPlainString();
    }

    private static String monthName(int month) {
        return Month.of(month).getDisplayName(TextStyle.FULL, Locale.ENGLISH);
    }

    private static String monthKey(int year, int month) {
        return String.format(Locale.ROOT, "%04d-%02d", year, month);
    }

    private static LocalDate parseDateSafe(String s) {
        try {
            return LocalDate.parse(s);
        } catch (Exception e) {
            return null;
        }
    }

    private static String pad(String s, int width) {
        return s.length() >= width ? s : s + " ".repeat(width - s.length());
    }

    private static String csv(String s) {
        if (s == null) {
            s = "";
        }
        if (s.contains(",") || s.contains("\"") || s.contains("\n") || s.contains("\r")) {
            return "\"" + s.replace("\"", "\"\"") + "\"";
        }
        return s;
    }

    private static int toInt(Object o, Path dataFile) {
        BigDecimal b;
        if (o instanceof BigDecimal x) {
            b = x;
        } else if (o instanceof Number n) {
            b = new BigDecimal(n.toString());
        } else if (o instanceof String s) {
            try {
                b = new BigDecimal(s.trim());
            } catch (NumberFormatException e) {
                throw corrupt(dataFile, "invalid integer '" + s + "'");
            }
        } else {
            throw corrupt(dataFile, "missing or non-numeric integer value");
        }
        // compareTo is cheap even for huge magnitudes, so check range before materializing an int.
        if (b.signum() < 0 || b.compareTo(MAX_ID) > 0) {
            throw corrupt(dataFile, "an id is out of range");
        }
        try {
            return b.intValueExact();
        } catch (ArithmeticException e) {
            throw corrupt(dataFile, "an id is not a whole number");
        }
    }

    private static BigDecimal toBig(Object o, Path dataFile) {
        if (o instanceof BigDecimal b) {
            return b;
        }
        if (o instanceof Number n) {
            return new BigDecimal(n.toString());
        }
        if (o instanceof String s) {
            try {
                return new BigDecimal(s.trim());
            } catch (NumberFormatException e) {
                throw corrupt(dataFile, "invalid amount '" + s + "'");
            }
        }
        throw corrupt(dataFile, "missing or non-numeric amount value");
    }

    private static Path homeDir() {
        String home = System.getProperty("tracker.home");
        String raw = (home != null && !home.isBlank()) ? home : System.getProperty("user.dir");
        try {
            return Path.of(raw);
        } catch (InvalidPathException e) {
            throw new UserError("Invalid data directory path '" + raw + "': " + e.getMessage());
        }
    }

    private static Path dataFile() {
        return homeDir().resolve(DATA_FILE_NAME);
    }
}

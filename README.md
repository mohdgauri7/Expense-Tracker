# Expense Tracker

A simple command-line application to manage your finances. Add, update, delete,
and view expenses, and get summaries of your spending — all stored in a plain
JSON file.

This is a solution to the
[roadmap.sh "Expense Tracker"](https://roadmap.sh/projects/expense-tracker)
backend project.

## Features

Core requirements:

- **Add** an expense with a description and amount.
- **Update** an existing expense.
- **Delete** an expense.
- **List** all expenses.
- **Summary** of all expenses.
- **Summary for a specific month** of the current year.

Extras:

- **Categories** – tag expenses with `--category` and filter `list` / `summary` by category.
- **Monthly budgets** – set a budget per month; adding an expense that pushes that
  month over budget prints a warning.
- **CSV export** – export all expenses to a CSV file.
- Robust error handling: rejects negative/zero or non-numeric amounts, missing
  required options, unknown commands, non-existent IDs, and corrupted data files.

## Requirements

- A JDK 21+ on your `PATH` (`javac` / `java`).

## Run

From this directory, use the launcher (compiles on first run / on change):

```bash
./expense-tracker <command> [options]
```

You can also compile and run manually:

```bash
javac -d out src/*.java
java -cp out ExpenseTracker <command> [options]
```

## Usage

```bash
$ ./expense-tracker add --description "Lunch" --amount 20
Expense added successfully (ID: 1)

$ ./expense-tracker add --description "Dinner" --amount 10
Expense added successfully (ID: 2)

$ ./expense-tracker list
ID  Date        Description  Amount
1   2024-08-06  Lunch        $20
2   2024-08-06  Dinner       $10

$ ./expense-tracker summary
Total expenses: $30

$ ./expense-tracker delete --id 2
Expense deleted successfully

$ ./expense-tracker summary
Total expenses: $20

$ ./expense-tracker summary --month 8
Total expenses for August: $20
```

### All commands

| Command | Description |
| --- | --- |
| `add --description D --amount A [--category C] [--date YYYY-MM-DD]` | Add an expense |
| `update --id N [--description D] [--amount A] [--category C] [--date ...]` | Update fields of an expense |
| `delete --id N` | Delete an expense |
| `list [--month M] [--category C]` | List expenses (optionally filtered) |
| `summary [--month M] [--category C]` | Total spending (optionally filtered) |
| `budget --month M [--year Y] [--amount A]` | Set a monthly budget (with `--amount`) or view it |
| `export [--output FILE]` | Export all expenses to CSV (default `expenses.csv`) |
| `help` | Show usage |

### Extra examples

```bash
# Categories
$ ./expense-tracker add --description "Groceries" --amount 45 --category Food
$ ./expense-tracker list --category Food
$ ./expense-tracker summary --category Food

# Budgets (warns when a month goes over)
$ ./expense-tracker budget --month 8 --amount 50
$ ./expense-tracker add --description "Concert" --amount 60 --date 2024-08-10
Expense added successfully (ID: 4)
Warning: You have exceeded your August budget — spent $60 of $50.

# Export
$ ./expense-tracker export --output my-expenses.csv
```

## Notes

- Data is stored as JSON in `expenses.json` next to the program (the launcher
  passes `-Dtracker.home` so the file stays with the project regardless of the
  current directory).
- Amounts must be greater than 0. `--month` filters to the given month of the
  current year. `--date` lets you back-date an expense (handy for testing the
  monthly summary).

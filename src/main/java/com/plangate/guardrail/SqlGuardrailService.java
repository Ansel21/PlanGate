package com.plangate.guardrail;

import net.sf.jsqlparser.JSQLParserException;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.ExpressionVisitorAdapter;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.expression.LongValue;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.Statements;
import net.sf.jsqlparser.statement.select.FromItem;
import net.sf.jsqlparser.statement.select.FromItemVisitorAdapter;
import net.sf.jsqlparser.statement.select.Join;
import net.sf.jsqlparser.statement.select.Limit;
import net.sf.jsqlparser.statement.select.OrderByElement;
import net.sf.jsqlparser.statement.select.ParenthesedFromItem;
import net.sf.jsqlparser.statement.select.ParenthesedSelect;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.SelectItem;
import net.sf.jsqlparser.statement.select.SetOperationList;
import net.sf.jsqlparser.statement.select.WithItem;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic SQL AST validator and normalizer using JSqlParser 5.x.
 * Enforces single read-only SELECT statements, blocks dangerous PostgreSQL functions,
 * and caps LIMIT at {@code maxLimit} (default 100).
 */
@Service
public class SqlGuardrailService {

    private static final Pattern MARKDOWN_FENCE = Pattern.compile(
            "^\\s*```(?:sql)?\\s*([\\s\\S]*?)\\s*```\\s*$",
            Pattern.CASE_INSENSITIVE
    );

    private static final Set<String> BLOCKED_FUNCTIONS = Set.of(
            "pg_sleep",
            "pg_read_file",
            "pg_read_binary_file",
            "pg_ls_dir",
            "pg_stat_file",
            "dblink",
            "dblink_exec",
            "dblink_connect",
            "lo_import",
            "lo_export",
            "pg_terminate_backend",
            "pg_cancel_backend"
    );

    private final long maxLimit;

    public SqlGuardrailService(@Value("${plangate.guardrail.max-limit:100}") long maxLimit) {
        this.maxLimit = maxLimit;
    }

    public GuardrailResult validateAndNormalize(String rawSql) {
        if (rawSql == null || rawSql.isBlank()) {
            return GuardrailResult.rejected("GUARDRAIL_EMPTY", "Generated SQL is empty.");
        }

        String cleaned = stripFencesAndTrailingSemicolons(rawSql);
        if (cleaned.isBlank()) {
            return GuardrailResult.rejected("GUARDRAIL_EMPTY", "Generated SQL is empty after cleanup.");
        }

        try {
            Statements parsedStatements = CCJSqlParserUtil.parseStatements(cleaned);
            List<Statement> statementList = parsedStatements.getStatements();
            if (statementList == null || statementList.size() != 1) {
                return GuardrailResult.rejected(
                        "GUARDRAIL_MULTI_STATEMENT",
                        "Only a single SQL SELECT statement is allowed; multiple statements were detected."
                );
            }
        } catch (JSQLParserException ex) {
            return GuardrailResult.rejected(
                    "SQL_SYNTAX_ERROR",
                    "SQL syntax could not be parsed: " + rootCauseMessage(ex)
            );
        }

        final Statement statement;
        try {
            statement = CCJSqlParserUtil.parse(cleaned);
        } catch (JSQLParserException ex) {
            return GuardrailResult.rejected(
                    "SQL_SYNTAX_ERROR",
                    "SQL syntax could not be parsed: " + rootCauseMessage(ex)
            );
        }

        if (!(statement instanceof Select select)) {
            return GuardrailResult.rejected(
                    "GUARDRAIL_NON_SELECT",
                    "Only read-only SELECT queries are permitted. Rejected statement type: "
                            + statement.getClass().getSimpleName()
            );
        }

        try {
            inspectSelect(select);
            enforceLimit(select);
        } catch (GuardrailViolationException ex) {
            return GuardrailResult.rejected(ex.errorType, ex.getMessage());
        }

        return GuardrailResult.accepted(select.toString());
    }

    public String stripFencesAndTrailingSemicolons(String rawSql) {
        String trimmed = rawSql.trim();
        Matcher matcher = MARKDOWN_FENCE.matcher(trimmed);
        if (matcher.matches()) {
            trimmed = matcher.group(1).trim();
        } else {
            if (trimmed.startsWith("```")) {
                int firstNewline = trimmed.indexOf('\n');
                if (firstNewline >= 0) {
                    trimmed = trimmed.substring(firstNewline + 1).trim();
                }
            }
            if (trimmed.endsWith("```")) {
                trimmed = trimmed.substring(0, trimmed.length() - 3).trim();
            }
        }

        while (trimmed.endsWith(";")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1).trim();
        }
        return trimmed;
    }

    private void inspectSelect(Select select) {
        if (select.getWithItemsList() != null) {
            for (WithItem<?> withItem : select.getWithItemsList()) {
                if (withItem.getSelect() != null) {
                    inspectSelect(withItem.getSelect());
                }
            }
        }

        ExpressionVisitorAdapter<Void> exprVisitor = new ExpressionVisitorAdapter<>() {
            @Override
            public <T> Void visit(Function function, T context) {
                String fnName = normalizeFunctionName(function);
                if (BLOCKED_FUNCTIONS.contains(fnName)) {
                    throw new GuardrailViolationException(
                            "GUARDRAIL_BLOCKED_FUNCTION",
                            "Dangerous PostgreSQL function is not allowed: " + fnName
                    );
                }
                return super.visit(function, context);
            }

            @Override
            public <T> Void visit(Select subSelect, T context) {
                inspectSelect(subSelect);
                return null;
            }
        };

        FromItemVisitorAdapter<Void> fromVisitor = new FromItemVisitorAdapter<>() {
            @Override
            public <T> Void visit(ParenthesedSelect parenthesedSelect, T context) {
                if (parenthesedSelect.getSelect() != null) {
                    inspectSelect(parenthesedSelect.getSelect());
                }
                return null;
            }

            @Override
            public <T> Void visit(ParenthesedFromItem parenthesedFromItem, T context) {
                if (parenthesedFromItem.getFromItem() != null) {
                    parenthesedFromItem.getFromItem().accept(this, context);
                }
                if (parenthesedFromItem.getJoins() != null) {
                    for (Join join : parenthesedFromItem.getJoins()) {
                        inspectJoin(join, this, exprVisitor, context);
                    }
                }
                return null;
            }
        };

        if (select instanceof PlainSelect plainSelect) {
            if (plainSelect.getIntoTables() != null && !plainSelect.getIntoTables().isEmpty()) {
                throw new GuardrailViolationException(
                        "GUARDRAIL_SELECT_INTO",
                        "SELECT INTO is not allowed in read-only mode."
                );
            }
            if (plainSelect.getSelectItems() != null) {
                for (SelectItem<?> item : plainSelect.getSelectItems()) {
                    item.accept(exprVisitor, null);
                }
            }
            if (plainSelect.getFromItem() != null) {
                plainSelect.getFromItem().accept(fromVisitor, null);
            }
            if (plainSelect.getJoins() != null) {
                for (Join join : plainSelect.getJoins()) {
                    inspectJoin(join, fromVisitor, exprVisitor, null);
                }
            }
            if (plainSelect.getWhere() != null) {
                plainSelect.getWhere().accept(exprVisitor, null);
            }
            if (plainSelect.getGroupBy() != null && plainSelect.getGroupBy().getGroupByExpressionList() != null) {
                for (Object expr : plainSelect.getGroupBy().getGroupByExpressionList()) {
                    if (expr instanceof Expression e) {
                        e.accept(exprVisitor, null);
                    }
                }
            }
            if (plainSelect.getHaving() != null) {
                plainSelect.getHaving().accept(exprVisitor, null);
            }
            if (plainSelect.getOrderByElements() != null) {
                for (OrderByElement orderBy : plainSelect.getOrderByElements()) {
                    if (orderBy.getExpression() != null) {
                        orderBy.getExpression().accept(exprVisitor, null);
                    }
                }
            }
        } else if (select instanceof SetOperationList setOpList) {
            if (setOpList.getSelects() != null) {
                for (Select branch : setOpList.getSelects()) {
                    inspectSelect(branch);
                }
            }
        } else if (select instanceof ParenthesedSelect parenthesedSelect) {
            if (parenthesedSelect.getSelect() != null) {
                inspectSelect(parenthesedSelect.getSelect());
            }
        }
    }

    private <S> void inspectJoin(
            Join join,
            FromItemVisitorAdapter<Void> fromVisitor,
            ExpressionVisitorAdapter<Void> exprVisitor,
            S context
    ) {
        FromItem rightItem = join.getRightItem();
        if (rightItem != null) {
            rightItem.accept(fromVisitor, context);
        }
        if (join.getOnExpressions() != null) {
            for (Expression onExpr : join.getOnExpressions()) {
                onExpr.accept(exprVisitor, context);
            }
        }
    }

    private void enforceLimit(Select select) {
        if (select instanceof PlainSelect plainSelect) {
            plainSelect.setLimit(capLimit(plainSelect.getLimit()));
        } else if (select instanceof SetOperationList setOpList) {
            setOpList.setLimit(capLimit(setOpList.getLimit()));
        } else if (select instanceof ParenthesedSelect parenthesedSelect && parenthesedSelect.getSelect() != null) {
            enforceLimit(parenthesedSelect.getSelect());
        }
    }

    private Limit capLimit(Limit existing) {
        if (existing == null || existing.getRowCount() == null) {
            Limit capped = existing != null ? existing : new Limit();
            capped.setRowCount(new LongValue(maxLimit));
            return capped;
        }
        Expression rowCount = existing.getRowCount();
        if (rowCount instanceof LongValue longValue) {
            if (longValue.getValue() > maxLimit || longValue.getValue() <= 0) {
                existing.setRowCount(new LongValue(maxLimit));
            }
            return existing;
        }
        existing.setRowCount(new LongValue(maxLimit));
        return existing;
    }

    private String normalizeFunctionName(Function function) {
        String name = function.getName();
        if (name == null && function.getMultipartName() != null && !function.getMultipartName().isEmpty()) {
            List<String> parts = function.getMultipartName();
            name = parts.get(parts.size() - 1);
        }
        if (name == null) {
            return "";
        }
        int dotIdx = name.lastIndexOf('.');
        String base = dotIdx >= 0 ? name.substring(dotIdx + 1) : name;
        return base.replace("\"", "").toLowerCase(Locale.ROOT).trim();
    }

    private static String rootCauseMessage(Throwable ex) {
        Throwable curr = ex;
        while (curr.getCause() != null && curr.getCause() != curr) {
            curr = curr.getCause();
        }
        return curr.getMessage() != null ? curr.getMessage() : ex.getMessage();
    }

    public record GuardrailResult(boolean valid, String sanitizedSql, String errorType, String errorMessage) {
        public static GuardrailResult accepted(String sanitizedSql) {
            return new GuardrailResult(true, sanitizedSql, null, null);
        }

        public static GuardrailResult rejected(String errorType, String errorMessage) {
            return new GuardrailResult(false, null, errorType, errorMessage);
        }
    }

    private static final class GuardrailViolationException extends RuntimeException {
        private final String errorType;

        private GuardrailViolationException(String errorType, String message) {
            super(message);
            this.errorType = errorType;
        }
    }
}

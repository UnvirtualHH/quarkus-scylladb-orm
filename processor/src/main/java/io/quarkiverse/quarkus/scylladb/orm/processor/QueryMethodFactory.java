package io.quarkiverse.quarkus.scylladb.orm.processor;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.*;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.MirroredTypeException;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.ElementFilter;

import com.palantir.javapoet.*;

import io.quarkiverse.quarkus.scylladb.orm.enums.ReturnType;
import io.quarkiverse.quarkus.scylladb.orm.mapping.Column;
import io.quarkiverse.quarkus.scylladb.orm.mapping.Queries;
import io.quarkiverse.quarkus.scylladb.orm.mapping.Query;
import io.quarkiverse.quarkus.scylladb.orm.processor.util.EntityFields;
import io.quarkiverse.quarkus.scylladb.orm.processor.util.MapperUtil;

/**
 * Factory for generating query methods from @Queries annotations.
 * Automatically adds .name() for @Enumerated parameters.
 * Supports structural parameters (e.g. :order, :sort) via String interpolation; {@code :limit}
 * is bound like any other value, after a client-side range check.
 */
final class QueryMethodFactory {

    // Regex patterns (compiled once for efficiency)
    private static final Pattern PARAM_PATTERN = Pattern.compile(":([A-Za-z_][A-Za-z0-9_]*)");
    private static final Pattern COLUMN_PATTERN = Pattern.compile("(\\w+)\\s*(=|<|>|<=|>=|IN)\\s*\\?");
    private static final Pattern LIMIT_ONE_PATTERN = Pattern.compile("\\bLIMIT\\s+1\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern SELECT_PATTERN = Pattern.compile("^\\s*SELECT\\b", Pattern.CASE_INSENSITIVE);
    // Anchored to the leading keyword, like SCHEMA_OR_TRUNCATE_LEADING below: a CQL
    // statement's verb is always first, so an unanchored search would misclassify a
    // statement that merely mentions the word in a string literal or identifier.
    private static final Pattern WRITE_PATTERN = Pattern.compile("^\\s*(INSERT|UPDATE|DELETE|TRUNCATE)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern SCHEMA_PATTERN = Pattern.compile("^\\s*(CREATE|ALTER|DROP)\\b",
            Pattern.CASE_INSENSITIVE);
    // Schema-altering / TRUNCATE statements always begin with the verb, so anchor the
    // guard to the leading keyword. This avoids false positives on string literals or
    // identifiers that merely contain these words (e.g. WHERE action = 'DROP').
    private static final Pattern SCHEMA_OR_TRUNCATE_LEADING = Pattern.compile(
            "^\\s*(CREATE|ALTER|DROP|TRUNCATE)\\b", Pattern.CASE_INSENSITIVE);

    /** Name of the local variable the generated method body holds the CQL in. */
    static final String QUERY_LOCAL_VARIABLE = "query";

    // Structural parameters that should be interpolated, not bound. Only names that stand
    // where CQL has no bind marker: ORDER BY takes a column name. "limit" is not here -
    // LIMIT accepts '?', and interpolating it made every distinct value its own prepared
    // statement. "offset" is only here so rejectOffset can name the problem.
    private static final Set<String> STRUCTURAL_PARAMS = Set.of("order", "orderby", "sort", "offset");

    /** The parameter name that is bound to {@code LIMIT ?} and range-checked by default. */
    private static final String LIMIT_PARAM = "limit";

    // Mutiny class names as constants
    private static final ClassName MUTINY_UNI = ClassName.get("io.smallrye.mutiny", "Uni");
    private static final ClassName MUTINY_MULTI = ClassName.get("io.smallrye.mutiny", "Multi");

    /**
     * The generated guard calls {@code String.matches(...)}, which compiles the pattern
     * from scratch and therefore drops any flags the {@link Pattern} constant was built
     * with. Inline flags survive that trip; a plain {@code Pattern.CASE_INSENSITIVE} did
     * not, which made the emitted check stricter than the one written here.
     */
    private static String patternForGeneratedMatches(Pattern pattern) {
        boolean caseInsensitive = (pattern.flags() & Pattern.CASE_INSENSITIVE) != 0;
        return caseInsensitive ? "(?i)" + pattern.pattern() : pattern.pattern();
    }

    // Allowed values for structural parameters (SQL injection prevention)
    private static final Pattern SAFE_ORDER_PATTERN = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*\\s+(ASC|DESC)$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern SAFE_INTEGER_PATTERN = Pattern.compile("^\\d+$");
    // For a structural parameter of no known kind: one unquoted CQL identifier, nothing else.
    private static final Pattern SAFE_IDENTIFIER_PATTERN = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*$");

    private QueryMethodFactory() {
    }

    static List<MethodSpec> buildQueryMethods(TypeElement entityType, boolean reactive, ProcessingEnvironment env) {
        return buildQueryMethods(entityType, reactive, env, new ArrayList<>());
    }

    /**
     * Builds the query methods and collects, into {@code constantCql}, the statement text
     * of every method whose CQL does not depend on its arguments. The generated
     * repository hands that list to {@code retainStatements(...)}, so those prepared
     * statements are held for the life of the repository.
     */
    static List<MethodSpec> buildQueryMethods(TypeElement entityType, boolean reactive, ProcessingEnvironment env,
            List<String> constantCql) {
        Objects.requireNonNull(entityType, "Entity type must not be null");
        Objects.requireNonNull(env, "ProcessingEnvironment must not be null");

        List<MethodSpec> methods = new ArrayList<>();
        Queries queriesAnnotation = entityType.getAnnotation(Queries.class);
        if (queriesAnnotation == null) {
            return methods;
        }

        // Track method names to detect duplicates
        Set<String> seenMethodNames = new HashSet<>();

        for (Query q : queriesAnnotation.value()) {
            if (q == null) {
                continue;
            }

            // Check for duplicate method names
            String methodName = q.name();
            if (methodName != null && !methodName.isBlank()) {
                if (!seenMethodNames.add(methodName)) {
                    env.getMessager().printMessage(
                            javax.tools.Diagnostic.Kind.ERROR,
                            "Duplicate @Query method name: '" + methodName + "'. Each query must have a unique name.",
                            entityType);
                    continue;
                }
            }

            try {
                methods.add(buildMethodForQuery(entityType, q, reactive, env, constantCql));
            } catch (Exception e) {
                // Log error but continue processing other queries. Naming the query is
                // the difference between a fixable message and a mystery: an entity can
                // declare a dozen of them.
                env.getMessager().printMessage(
                        javax.tools.Diagnostic.Kind.ERROR,
                        "Failed to generate query method for @Query '" + methodName + "': " + e.getMessage(),
                        entityType);
            }
        }
        return methods;
    }

    private static MethodSpec buildMethodForQuery(TypeElement entityType, Query q, boolean reactive,
            ProcessingEnvironment env, List<String> constantCql) {

        String methodName = q.name();
        String cql = q.cql();
        ReturnType returnType = q.returnType();

        // Validate inputs
        if (methodName == null || methodName.isBlank()) {
            throw new IllegalArgumentException("Query method name must not be blank");
        }
        if (cql == null || cql.isBlank()) {
            throw new IllegalArgumentException("Query CQL must not be blank for method: " + methodName);
        }

        // Least-privilege guard: reject schema-altering / TRUNCATE statements unless the
        // query explicitly opts in. A high-traffic application role should not hold
        // schema/truncate permissions, and this prevents such statements from being
        // generated by accident.
        if (SCHEMA_OR_TRUNCATE_LEADING.matcher(cql).find() && !q.allowSchemaChanges()) {
            throw new IllegalArgumentException(
                    "Schema-altering (CREATE/ALTER/DROP) or TRUNCATE statements are not allowed in @Query "
                            + "by default for method '" + methodName + "'. Set @Query(allowSchemaChanges = true) "
                            + "to opt in, and ensure the database role has the required grants.");
        }

        // Auto-detect SINGLE return type for LIMIT 1 queries
        if (returnType == ReturnType.LIST && LIMIT_ONE_PATTERN.matcher(cql).find()) {
            returnType = ReturnType.SINGLE;
        }

        // --- Projection support: check for resultClass ---
        TypeMirror resultClassMirror = getResultClassMirror(q);
        boolean isProjection = resultClassMirror != null
                && resultClassMirror.getKind() != TypeKind.VOID;

        checkReturnTypeOfConditional(entityType, cql, returnType, isProjection, methodName, env);

        // Rows of a non-projection SELECT go through the entity mapper, which reads every
        // mapped column — so the select list has to cover them. Checked here rather than
        // left to fail at runtime.
        boolean mapsRowsToEntity = !isProjection
                && (returnType == ReturnType.LIST || returnType == ReturnType.SINGLE);
        if (mapsRowsToEntity && isSelect(cql)) {
            cql = alignSelectListWithEntityColumns(cql, EntityFields.mappedColumnNames(entityType, env), methodName);
        }

        // Extract and classify parameters
        List<String> paramNames = extractParamNames(cql);
        List<String> structuralParams = new ArrayList<>();
        for (String p : paramNames) {
            if (isStructural(p, q)) {
                structuralParams.add(p);
            }
        }
        rejectOffset(structuralParams, methodName);

        List<String> bindableParams = new ArrayList<>(paramNames);
        bindableParams.removeAll(structuralParams);

        MethodSpec.Builder mb = MethodSpec.methodBuilder(methodName)
                .addModifiers(Modifier.PUBLIC);

        // Add parameters. A name that appears several times in the CQL — "WHERE created
        // >= :ts AND updated >= :ts" — is one method parameter bound to several markers,
        // not several parameters: emitting it once per occurrence produced a signature
        // with duplicate names, and a javac error pointing at generated code rather than
        // at the @Query. The per-occurrence lists below stay as they are, because the
        // argument lists must have one entry per marker.
        Map<String, TypeName> paramTypes = new LinkedHashMap<>();
        for (String p : new LinkedHashSet<>(paramNames)) {
            TypeName type = resolveParamType(entityType, p, q, env);
            paramTypes.put(p, type);
            mb.addParameter(type, p);
        }

        // Build the processed CQL. Structural params become %s for String.format (with any
        // literal % escaped); bindable :name params become positional ? placeholders.
        // Both passes are token-safe to avoid prefix collisions like :id and :id2.
        String processedCql;
        if (!structuralParams.isEmpty()) {
            processedCql = replaceStructuralParamsWithFormat(cql, new HashSet<>(structuralParams));
            processedCql = replaceBindableParamsWithPositional(processedCql, bindableParams);
        } else {
            processedCql = replaceBindableParamsWithPositional(cql, bindableParams);
        }

        // A bound :limit is a value like any other, but the server's answer to 0 or a
        // negative number names neither the method nor the argument. Checked here.
        for (Map.Entry<String, TypeName> param : paramTypes.entrySet()) {
            if (isBoundLimit(param.getKey(), q)) {
                addBoundLimitValidation(mb, param.getKey(), param.getValue(), methodName);
            }
        }

        // Build query string with validation for structural params
        if (!structuralParams.isEmpty()) {
            // One guard per distinct name: a name used twice is one parameter, and a
            // second guard would declare its local a second time.
            for (String sp : new LinkedHashSet<>(structuralParams)) {
                addStructuralParamValidation(mb, sp);
            }

            // Interpolate the string that was checked, never the parameter itself: for
            // anything but a String, String.format calls toString() again, and nothing
            // makes that return what the guard saw.
            mb.addStatement("String " + QUERY_LOCAL_VARIABLE + " = String.format($S, $L)",
                    processedCql,
                    String.join(", ", structuralParams.stream().map(QueryMethodFactory::checkedLocal).toList()));
        } else {
            mb.addStatement("String " + QUERY_LOCAL_VARIABLE + " = $S", processedCql);
            constantCql.add(processedCql);
        }

        List<String> bindableParamExpressions = new ArrayList<>(bindableParams.size());
        for (String p : bindableParams) {
            VariableElement field = findFieldByName(entityType, p);
            if (field != null && isEnumField(field, env) && hasEnumeratedAnnotation(field)) {
                bindableParamExpressions.add(p + " != null ? " + p + ".name() : null");
            } else {
                bindableParamExpressions.add(p);
            }
        }

        if (isProjection) {
            return buildProjectionMethod(reactive, mb, returnType, resultClassMirror,
                    bindableParamExpressions, env);
        }

        // Detect query type
        boolean isSelect = isSelect(cql);
        boolean isWrite = isWrite(cql);
        boolean isConditional = isConditional(cql);
        boolean isSchema = isSchema(cql);
        boolean isReturning = isReturning(cql);

        // Generate method body based on query type
        if (isSelect) {
            generateSelectMethodBody(mb, entityType, reactive, returnType, bindableParamExpressions);
        } else if (isConditional && !isReturning) {
            generateConditionalMethodBody(mb, entityType, reactive, returnType, bindableParamExpressions);
        } else if (isReturning) {
            generateSelectMethodBody(mb, entityType, reactive, returnType, bindableParamExpressions);
        } else if (isWrite || isSchema) {
            generateExecuteMethodBody(mb, reactive, returnType, bindableParamExpressions);
        } else {
            generateExecuteMethodBody(mb, reactive, returnType, bindableParamExpressions);
        }

        return mb.build();
    }

    // --------------------------------------------------
    // Validation for SQL Injection Prevention
    // --------------------------------------------------

    /**
     * The local variable holding a structural parameter's checked text. {@code $} cannot
     * occur in a {@code :name} marker, so this cannot collide with a method parameter.
     */
    static String checkedLocal(String paramName) {
        return paramName + "$cql";
    }

    /**
     * Emits the guard for a structural parameter.
     * <p>
     * Structural parameters are interpolated into the CQL rather than bound, so this
     * validation is the only thing between the caller's string and the statement. It runs
     * before the value reaches {@link String#format}, and it checks the very string that
     * is interpolated ({@link #checkedLocal}), so a value whose {@code toString()} changes
     * between two calls cannot slip past it.
     * <p>
     * Every structural parameter gets a check. {@code order}/{@code orderby}/{@code sort}
     * must be {@code column ASC|DESC}, {@code limit}/{@code offset} a non-negative integer.
     * Any other name — reachable through {@code binding = Binding.STRUCTURAL} — must be a
     * single unquoted identifier: enough for a column name or a keyword such as
     * {@code ASC}, and nothing that could end the clause it stands in (no whitespace,
     * quotes, {@code ;}, comments, parentheses or dots). Such a parameter used to be
     * interpolated with no check at all.
     */
    private static void addStructuralParamValidation(MethodSpec.Builder mb, String paramName) {
        String paramLower = paramName.toLowerCase(Locale.ROOT);
        String checked = checkedLocal(paramName);

        // A null would be interpolated as the literal text "null" and produce a CQL
        // syntax error from the server, far away from the actual mistake.
        mb.beginControlFlow("if ($L == null)", paramName);
        mb.addStatement("throw new $T($S)", IllegalArgumentException.class,
                "Structural parameter '" + paramName + "' must not be null: it is interpolated into the "
                        + "CQL, not bound, so there is no null to bind.");
        mb.endControlFlow();

        mb.addStatement("String $L = String.valueOf($L)", checked, paramName);

        Pattern pattern;
        String message;
        if (paramLower.equals("order") || paramLower.equals("orderby") || paramLower.equals("sort")) {
            pattern = SAFE_ORDER_PATTERN;
            message = "Invalid order parameter format (expected 'column ASC/DESC'): ";
        } else if (paramLower.equals("limit") || paramLower.equals("offset")) {
            pattern = SAFE_INTEGER_PATTERN;
            message = "Invalid numeric parameter: ";
        } else {
            pattern = SAFE_IDENTIFIER_PATTERN;
            message = "Invalid structural parameter '" + paramName
                    + "' (expected a single identifier: letters, digits and underscores, not starting with a digit): ";
        }
        mb.beginControlFlow("if (!$L.matches($S))", checked, patternForGeneratedMatches(pattern));
        mb.addStatement("throw new $T($S + $L)", IllegalArgumentException.class, message, checked);
        mb.endControlFlow();
    }

    /**
     * Emits the guard for a {@code :limit} that is bound to {@code LIMIT ?}.
     * <p>
     * CQL's {@code LIMIT} takes an {@code int}, so only {@code Integer} and {@code int}
     * can be bound to it; anything else would fail in the driver's codec lookup on every
     * call. {@code Binding.STRUCTURAL} still accepts other types, as before.
     */
    private static void addBoundLimitValidation(MethodSpec.Builder mb, String paramName, TypeName type,
            String methodName) {
        boolean primitive = TypeName.INT.equals(type);
        if (!primitive && !ClassName.get(Integer.class).equals(type)) {
            throw new IllegalArgumentException(
                    "@Query '" + methodName + "' binds ':" + paramName + "' to CQL LIMIT, which takes an int, but "
                            + "the parameter is declared as " + type + ". Declare it as Integer or int, or keep "
                            + "the old interpolation with @Query.Param(name = \"" + paramName
                            + "\", type = ..., binding = Binding.STRUCTURAL).");
        }
        if (!primitive) {
            mb.beginControlFlow("if ($L == null)", paramName);
            mb.addStatement("throw new $T($S)", IllegalArgumentException.class,
                    "Parameter '" + paramName + "' must not be null: CQL LIMIT needs a value.");
            mb.endControlFlow();
        }
        mb.beginControlFlow("if ($L < 1)", paramName);
        mb.addStatement("throw new $T($S + $L)", IllegalArgumentException.class,
                "Parameter '" + paramName + "' must be at least 1, got ", paramName);
        mb.endControlFlow();
    }

    // --------------------------------------------------
    // Lightweight transactions
    // --------------------------------------------------

    /**
     * Matches the return type against whether the statement is a lightweight
     * transaction, whose only reliable result is the boolean {@code [applied]} column.
     * <ul>
     * <li>{@code APPLIED} needs a conditional statement: anything else has no
     * {@code [applied]} column to return. It maps no rows, so it takes no
     * {@code resultClass} either.</li>
     * <li>{@code SCALAR} on a conditional statement reads {@code [applied]} as a
     * {@code Long} and fails in the codec on every call. That is knowable now.</li>
     * <li>{@code VOID} on a conditional statement stays allowed, for writes that do not
     * care whether they won, but the discarded outcome is worth a warning.</li>
     * </ul>
     */
    static void checkReturnTypeOfConditional(TypeElement entityType, String cql, ReturnType returnType,
            boolean isProjection, String methodName, ProcessingEnvironment env) {
        boolean lwt = isLightweightTransaction(cql);
        if (returnType == ReturnType.APPLIED) {
            if (!lwt) {
                throw new IllegalArgumentException(
                        "@Query '" + methodName + "' uses ReturnType.APPLIED, but its CQL is not a lightweight "
                                + "transaction: APPLIED needs an IF / IF NOT EXISTS / IF EXISTS clause, which is "
                                + "what makes the database return the [applied] column.");
            }
            if (isProjection) {
                throw new IllegalArgumentException(
                        "@Query '" + methodName + "' uses ReturnType.APPLIED together with a resultClass. APPLIED "
                                + "returns the [applied] column as a boolean and maps no rows; remove resultClass.");
            }
        }
        if (lwt && returnType == ReturnType.SCALAR) {
            throw new IllegalArgumentException(
                    "@Query '" + methodName + "' is a lightweight transaction (IF ...) with ReturnType.SCALAR. Its "
                            + "first column is the boolean [applied], not a number, so reading it as a Long fails at "
                            + "runtime. Use ReturnType.APPLIED to get whether the write was applied.");
        }
        if (lwt && returnType == ReturnType.VOID) {
            env.getMessager().printMessage(
                    javax.tools.Diagnostic.Kind.WARNING,
                    "@Query '" + methodName + "' is a lightweight transaction (IF ...) but returns VOID, so its "
                            + "[applied] column is discarded and the caller cannot tell whether the condition held. "
                            + "Use ReturnType.APPLIED if that matters.",
                    entityType);
        }
    }

    /**
     * A conditional write: the statements whose result carries {@code [applied]}, and the
     * ones {@link #buildMethodForQuery} routes to the conditional body.
     */
    static boolean isLightweightTransaction(String cql) {
        return !isSelect(cql) && isConditional(cql);
    }

    // --------------------------------------------------
    // Select list vs. entity columns
    // --------------------------------------------------

    private static final Pattern SELECT_LIST_PATTERN = Pattern.compile(
            "^(\\s*SELECT\\s+)(?:(DISTINCT\\s+))?(.+?)(\\s+FROM\\b.*)$",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    /**
     * Reconciles a {@code @Query}'s select list with the columns the entity mapper reads.
     * <p>
     * The generated mapper reads <em>every</em> mapped field of the entity, so a query
     * that selects a subset and maps back to the entity fails at runtime with
     * {@code IllegalArgumentException: <column> is not a column in this row}. That is a
     * build-time-knowable mistake, so it is reported at build time.
     * <p>
     * A {@code SELECT *} is rewritten to the explicit column list instead of being
     * rejected: it is correct either way, but the driver warns that wildcard selects can
     * be invalidated on CQL4 (risking broken deserialization) and works around it by
     * requesting result metadata on every execution.
     *
     * @return the CQL to generate from, possibly with {@code *} expanded
     * @throws IllegalArgumentException if the select list provably misses mapped columns
     */
    static String alignSelectListWithEntityColumns(String cql, List<String> entityColumns, String methodName) {
        Matcher matcher = SELECT_LIST_PATTERN.matcher(cql);
        if (!matcher.matches()) {
            return cql;
        }

        String selectList = matcher.group(3).trim();
        if ("*".equals(selectList)) {
            return matcher.group(1) + orEmpty(matcher.group(2)) + String.join(", ", entityColumns)
                    + matcher.group(4);
        }

        List<String> selected = new ArrayList<>();
        for (String item : selectList.split(",")) {
            String trimmed = item.trim();
            // Function calls, aliases and anything else non-trivial are out of scope -
            // guessing there would turn a working query into a build failure.
            if (trimmed.isEmpty() || trimmed.contains("(") || trimmed.matches("(?i).*\\bAS\\b.*")
                    || trimmed.contains(" ")) {
                return cql;
            }
            selected.add(trimmed.toLowerCase(Locale.ROOT));
        }

        List<String> missing = entityColumns.stream()
                .filter(column -> !selected.contains(column.toLowerCase(Locale.ROOT)))
                .toList();
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException(
                    "@Query '" + methodName + "' selects only " + selected + " but maps its rows back to the "
                            + "entity, whose mapper reads every column. Missing: " + missing
                            + ". Either select all entity columns (or use SELECT *, which is expanded "
                            + "automatically), or declare a projection via @Query(resultClass = ...).");
        }
        return cql;
    }

    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }

    // --------------------------------------------------
    // Query Type Helpers
    // --------------------------------------------------

    static boolean isStructuralParam(String name) {
        return STRUCTURAL_PARAMS.contains(name.toLowerCase(Locale.ROOT));
    }

    /**
     * Whether {@code name} is interpolated rather than bound. An explicit
     * {@code @Query.Param(binding = ...)} wins over the name heuristic, so a column that
     * happens to be called {@code sort} or {@code limit} can still be queried.
     */
    static boolean isStructural(String name, Query q) {
        return switch (bindingOf(name, q)) {
            case STRUCTURAL -> true;
            case BOUND -> false;
            case AUTO -> isStructuralParam(name);
        };
    }

    /**
     * Whether {@code name} is the {@code :limit} of a {@code LIMIT} clause: bound, but
     * typed {@code Integer} and range-checked. Only under {@code Binding.AUTO}; an
     * explicit {@code BOUND} makes it an ordinary value (a column that happens to be
     * called {@code limit}), an explicit {@code STRUCTURAL} keeps the interpolation.
     */
    static boolean isBoundLimit(String name, Query q) {
        return LIMIT_PARAM.equalsIgnoreCase(name) && bindingOf(name, q) == Query.Binding.AUTO;
    }

    private static Query.Binding bindingOf(String name, Query q) {
        for (Query.Param p : q.paramTypes()) {
            if (p.name().equals(name)) {
                return p.binding();
            }
        }
        return Query.Binding.AUTO;
    }

    /**
     * CQL has no {@code OFFSET}. A structural {@code :offset} could only ever be
     * interpolated into a clause the server rejects, so say so here rather than at the
     * first call in production.
     */
    private static void rejectOffset(List<String> structuralParams, String methodName) {
        for (String p : structuralParams) {
            if (p.equalsIgnoreCase("offset")) {
                throw new IllegalArgumentException(
                        "@Query '" + methodName + "' uses the structural parameter ':" + p + "', but CQL has no "
                                + "OFFSET clause — Scylla pages with a paging state, not a row offset. Use "
                                + "queryPaged(...) with a Pageable, or, if this is genuinely a column named '"
                                + p + "', bind it with @Query.Param(name = \"" + p
                                + "\", type = ..., binding = Binding.BOUND).");
            }
        }
    }

    static boolean isSelect(String cql) {
        return SELECT_PATTERN.matcher(cql.trim()).find();
    }

    static boolean isWrite(String cql) {
        return WRITE_PATTERN.matcher(cql).find();
    }

    // "IF EXISTS" / "IF NOT EXISTS" / "IF col = ..." always follow the SET or VALUES
    // clause, so require the keyword to stand alone rather than appear anywhere -
    // including inside a string literal such as SET note = 'if you like'.
    private static final Pattern CONDITIONAL_PATTERN = Pattern.compile(
            "\\bIF\\s+(NOT\\s+)?(EXISTS\\b|[A-Za-z_][A-Za-z0-9_]*\\s*(=|<|>|<=|>=))",
            Pattern.CASE_INSENSITIVE);

    static boolean isConditional(String cql) {
        return CONDITIONAL_PATTERN.matcher(cql).find()
                && !cql.toUpperCase(Locale.ROOT).contains(" RETURNING ");
    }

    static boolean isReturning(String cql) {
        return cql.toUpperCase(Locale.ROOT).contains(" RETURNING ");
    }

    static boolean isSchema(String cql) {
        return SCHEMA_PATTERN.matcher(cql).find();
    }

    // --------------------------------------------------
    // Body Generation
    // --------------------------------------------------

    private static void generateSelectMethodBody(MethodSpec.Builder mb, TypeElement entityType, boolean reactive,
            ReturnType returnType, List<String> paramExpressions) {
        switch (returnType) {
            case LIST -> {
                if (reactive) {
                    mb.returns(ParameterizedTypeName.get(MUTINY_MULTI, TypeName.get(entityType.asType())));
                } else {
                    mb.returns(ParameterizedTypeName.get(ClassName.get(List.class),
                            TypeName.get(entityType.asType())));
                }
                addCall(mb, "query", paramExpressions, true);
            }
            case SINGLE -> {
                if (reactive) {
                    mb.returns(ParameterizedTypeName.get(MUTINY_UNI, TypeName.get(entityType.asType())));
                } else {
                    mb.returns(TypeName.get(entityType.asType()));
                }
                addCall(mb, "querySingle", paramExpressions, true);
            }
            case SCALAR -> {
                if (reactive) {
                    mb.returns(ParameterizedTypeName.get(MUTINY_UNI, ClassName.get(Long.class)));
                } else {
                    mb.returns(ClassName.get(Long.class));
                }
                addCall(mb, "queryScalar", paramExpressions, true);
            }
            case VOID -> {
                if (reactive) {
                    mb.returns(ParameterizedTypeName.get(MUTINY_UNI, ClassName.get(Void.class)));
                } else {
                    mb.returns(TypeName.VOID);
                }
                addCall(mb, "execute", paramExpressions, reactive);
            }
        }
    }

    private static void generateConditionalMethodBody(
            MethodSpec.Builder mb,
            TypeElement entityType,
            boolean reactive,
            ReturnType returnType,
            List<String> paramExpressions) {
        switch (returnType) {
            case VOID -> {
                if (reactive) {
                    mb.returns(ParameterizedTypeName.get(MUTINY_UNI, ClassName.get(Void.class)));
                } else {
                    mb.returns(TypeName.VOID);
                }
                addCall(mb, "execute", paramExpressions, reactive);
            }
            case SCALAR -> {
                if (reactive) {
                    mb.returns(ParameterizedTypeName.get(MUTINY_UNI, ClassName.get(Long.class)));
                } else {
                    mb.returns(ClassName.get(Long.class));
                }
                addCall(mb, "queryScalar", paramExpressions, true);
            }
            case APPLIED -> {
                if (reactive) {
                    mb.returns(ParameterizedTypeName.get(MUTINY_UNI, ClassName.get(Boolean.class)));
                } else {
                    mb.returns(TypeName.BOOLEAN);
                }
                addCall(mb, "queryApplied", paramExpressions, true);
            }
            case LIST, SINGLE -> {
                if (reactive) {
                    mb.returns(ParameterizedTypeName.get(MUTINY_UNI, TypeName.get(entityType.asType())));
                } else {
                    mb.returns(TypeName.get(entityType.asType()));
                }
                // Not querySingle: that marks the statement idempotent, and the driver
                // would retry an LWT that may already have been applied.
                addCall(mb, "queryConditional", paramExpressions, true);
            }
        }
    }

    private static void generateExecuteMethodBody(MethodSpec.Builder mb, boolean reactive, ReturnType returnType,
            List<String> paramExpressions) {
        if (returnType == ReturnType.SCALAR) {
            if (reactive) {
                mb.returns(ParameterizedTypeName.get(MUTINY_UNI, ClassName.get(Long.class)));
            } else {
                mb.returns(ClassName.get(Long.class));
            }
            addCall(mb, "queryScalar", paramExpressions, true);
            return;
        }
        if (reactive) {
            mb.returns(ParameterizedTypeName.get(MUTINY_UNI, ClassName.get(Void.class)));
        } else {
            mb.returns(TypeName.VOID);
        }
        addCall(mb, "execute", paramExpressions, reactive);
    }

    private static void addCall(MethodSpec.Builder mb, String methodName, List<String> paramExpressions, boolean hasReturn) {
        String prefix = hasReturn ? "return " : "";
        if (paramExpressions.isEmpty()) {
            mb.addStatement(prefix + "$L(" + QUERY_LOCAL_VARIABLE + ")", methodName);
        } else {
            mb.addStatement(prefix + "$L(" + QUERY_LOCAL_VARIABLE + ", $L)", methodName, String.join(", ", paramExpressions));
        }
    }

    // --------------------------------------------------
    // Param Handling
    // --------------------------------------------------

    static List<String> extractParamNames(String cql) {
        List<String> params = new ArrayList<>();
        Matcher matcher = PARAM_PATTERN.matcher(cql);
        while (matcher.find()) {
            params.add(matcher.group(1));
        }

        // Fallback to positional parameter guessing if named params not found
        if (params.isEmpty() && cql.contains("?")) {
            params.addAll(guessParamNamesFromCql(cql));
        }

        return params;
    }

    static List<String> guessParamNamesFromCql(String cql) {
        List<String> guessed = new ArrayList<>();
        String upper = cql.toUpperCase(Locale.ROOT);

        // Try to extract column names from WHERE clauses
        Matcher m = COLUMN_PATTERN.matcher(cql);
        while (m.find()) {
            guessed.add(toCamelCase(m.group(1)));
        }

        // Count total ? placeholders
        int questionCount = (int) cql.chars().filter(ch -> ch == '?').count();

        // Fill remaining params with generic names
        while (guessed.size() < questionCount) {
            if (guessed.size() == questionCount - 1 && upper.matches(".*\\bLIMIT\\s+\\?.*")) {
                guessed.add("limit");
            } else {
                guessed.add("param" + (guessed.size() + 1));
            }
        }
        return makeValidJavaParamNames(guessed);
    }

    /**
     * Turns guessed names into something that can actually appear in a method signature.
     * <p>
     * The guesses come from column names, so they can repeat ({@code WHERE a = ? AND a = ?}),
     * collide with a Java keyword ({@code WHERE class = ?}) or with the local variable the
     * generated body uses for the CQL string. Any of those produced a method that did not
     * compile, with an error pointing at generated code rather than at the {@code @Query}.
     */
    static List<String> makeValidJavaParamNames(List<String> names) {
        List<String> result = new ArrayList<>(names.size());
        Set<String> used = new HashSet<>();
        for (String name : names) {
            String candidate = name;
            if (SourceVersion.isKeyword(candidate) || QUERY_LOCAL_VARIABLE.equals(candidate)
                    || !SourceVersion.isIdentifier(candidate)) {
                candidate = candidate + "Param";
            }
            String unique = candidate;
            for (int i = 2; !used.add(unique); i++) {
                unique = candidate + i;
            }
            result.add(unique);
        }
        return result;
    }

    static String toCamelCase(String column) {
        if (column == null || column.isEmpty()) {
            return column;
        }

        String[] parts = column.split("_");
        StringBuilder sb = new StringBuilder(parts[0].toLowerCase(Locale.ROOT));
        for (int i = 1; i < parts.length; i++) {
            if (!parts[i].isEmpty()) {
                sb.append(parts[i].substring(0, 1).toUpperCase(Locale.ROOT))
                        .append(parts[i].substring(1).toLowerCase(Locale.ROOT));
            }
        }
        return sb.toString();
    }

    private static TypeName resolveParamType(TypeElement entityType, String paramName, Query q, ProcessingEnvironment env) {
        // Check explicit param types first
        for (Query.Param p : q.paramTypes()) {
            if (p.name().equals(paramName)) {
                try {
                    return TypeName.get(p.type());
                } catch (MirroredTypeException mte) {
                    return TypeName.get(mte.getTypeMirror());
                }
            }
        }

        // Special handling for common structural params. Only when the parameter really
        // is structural: with binding = BOUND, ':limit' is an ordinary value and its type
        // comes from the entity field like any other.
        String paramLower = paramName.toLowerCase(Locale.ROOT);
        if (isBoundLimit(paramName, q)) {
            return ClassName.get(Integer.class);
        }
        if (isStructural(paramName, q)) {
            if (paramLower.equals("limit") || paramLower.equals("offset")) {
                return ClassName.get(Integer.class);
            }
            if (paramLower.equals("order") || paramLower.equals("orderby") || paramLower.equals("sort")) {
                return ClassName.get(String.class);
            }
        }

        // Try to match with entity field (case-sensitive)
        VariableElement field = findFieldByName(entityType, paramName);
        if (field != null) {
            return TypeName.get(field.asType());
        }

        // Fallback to Object with a warning
        env.getMessager().printMessage(
                javax.tools.Diagnostic.Kind.WARNING,
                "Could not resolve type for parameter '" + paramName + "' in entity " +
                        entityType.getSimpleName() + ". Using Object type. " +
                        "Consider adding explicit @Query.Param type annotation.",
                entityType);
        return ClassName.get(Object.class);
    }

    /**
     * Replaces structural params (:limit, :order, ...) with {@code %s} placeholders for
     * {@link String#format}, token-safe (no prefix collisions). Any literal {@code %} in
     * the surrounding CQL is escaped to {@code %%} so it survives String.format. Bindable
     * {@code :name} params are left untouched for the subsequent positional pass.
     */
    static String replaceStructuralParamsWithFormat(String cql, Set<String> structural) {
        Matcher matcher = PARAM_PATTERN.matcher(cql);
        StringBuilder out = new StringBuilder();
        int last = 0;
        while (matcher.find()) {
            out.append(escapeFormat(cql.substring(last, matcher.start())));
            if (structural.contains(matcher.group(1))) {
                out.append("%s");
            } else {
                // Keep :name for the positional pass (escape any % defensively).
                out.append(escapeFormat(matcher.group(0)));
            }
            last = matcher.end();
        }
        out.append(escapeFormat(cql.substring(last)));
        return out.toString();
    }

    private static String escapeFormat(String s) {
        return s.replace("%", "%%");
    }

    static String replaceBindableParamsWithPositional(String cql, List<String> bindableParams) {
        if (bindableParams.isEmpty()) {
            return cql;
        }
        Set<String> bindable = new HashSet<>(bindableParams);
        Matcher matcher = PARAM_PATTERN.matcher(cql);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            String name = matcher.group(1);
            if (bindable.contains(name)) {
                matcher.appendReplacement(out, "?");
            } else {
                matcher.appendReplacement(out, Matcher.quoteReplacement(matcher.group(0)));
            }
        }
        matcher.appendTail(out);
        return out.toString();
    }

    // --------------------------------------------------
    // Helpers
    // --------------------------------------------------

    private static VariableElement findFieldByName(TypeElement entityType, String name) {
        // First try exact match (case-sensitive)
        for (VariableElement field : ElementFilter.fieldsIn(entityType.getEnclosedElements())) {
            if (field.getSimpleName().toString().equals(name)) {
                return field;
            }
        }

        // Fallback to case-insensitive match
        String nameLower = name.toLowerCase(Locale.ROOT);
        for (VariableElement field : ElementFilter.fieldsIn(entityType.getEnclosedElements())) {
            if (field.getSimpleName().toString().toLowerCase(Locale.ROOT).equals(nameLower)) {
                return field;
            }
        }

        return null;
    }

    private static boolean isEnumField(VariableElement field, ProcessingEnvironment env) {
        TypeMirror fieldType = field.asType();
        if (fieldType.getKind() != TypeKind.DECLARED) {
            return false;
        }

        DeclaredType declaredType = (DeclaredType) fieldType;
        Element element = declaredType.asElement();
        if (element.getKind() != ElementKind.ENUM) {
            return false;
        }

        // Double-check by verifying it's a subtype of java.lang.Enum
        TypeElement enumTypeElement = env.getElementUtils().getTypeElement("java.lang.Enum");
        if (enumTypeElement == null) {
            // Fallback if Enum type not found (shouldn't happen)
            return element.getKind() == ElementKind.ENUM;
        }

        TypeMirror enumType = env.getTypeUtils().erasure(enumTypeElement.asType());
        TypeMirror erasedFieldType = env.getTypeUtils().erasure(fieldType);
        return env.getTypeUtils().isSubtype(erasedFieldType, enumType);
    }

    private static boolean hasEnumeratedAnnotation(VariableElement field) {
        return field.getAnnotationMirrors().stream()
                .anyMatch(a -> a.getAnnotationType().toString().endsWith(".Enumerated"));
    }

    // --------------------------------------------------
    // Projection Support
    // --------------------------------------------------

    private static TypeMirror getResultClassMirror(Query q) {
        try {
            q.resultClass();
            return null;
        } catch (MirroredTypeException mte) {
            return mte.getTypeMirror();
        }
    }

    private static MethodSpec buildProjectionMethod(
            boolean reactive,
            MethodSpec.Builder mb,
            ReturnType returnType,
            TypeMirror resultClassMirror,
            List<String> paramExpressions,
            ProcessingEnvironment env) {

        TypeElement resultType = (TypeElement) env.getTypeUtils().asElement(resultClassMirror);
        ClassName resultClassName = ClassName.get(resultType);

        boolean isList = (returnType == ReturnType.LIST);

        // Determine repository method to call
        String repoCall = isList ? "queryProjectionList" : "queryProjection";

        // Set return type
        if (isList) {
            if (reactive) {
                mb.returns(ParameterizedTypeName.get(MUTINY_MULTI, resultClassName));
            } else {
                mb.returns(ParameterizedTypeName.get(ClassName.get(List.class), resultClassName));
            }
        } else {
            if (reactive) {
                mb.returns(ParameterizedTypeName.get(MUTINY_UNI, resultClassName));
            } else {
                mb.returns(resultClassName);
            }
        }

        // Build the mapping lambda
        CodeBlock mapperLambda;
        if (resultType.getKind() == ElementKind.RECORD) {
            mapperLambda = buildRecordMapperLambda(resultType, resultClassName, env);
        } else {
            mapperLambda = buildDtoMapperLambda(resultType, resultClassName, env);
        }

        // Build the return statement
        if (paramExpressions.isEmpty()) {
            mb.addStatement("return $L(" + QUERY_LOCAL_VARIABLE + ", $L)", repoCall, mapperLambda);
        } else {
            mb.addStatement("return $L(" + QUERY_LOCAL_VARIABLE + ", $L, $L)", repoCall, mapperLambda,
                    String.join(", ", paramExpressions));
        }

        return mb.build();
    }

    /**
     * The column a projection field or record component is read from: its
     * {@code @Column} value, or its Java name.
     * <p>
     * It used to be the Java name only. The entity's {@code @Column} mappings cannot help
     * here — the DTO is a different class — so a {@code full_name} column could only reach
     * a {@code fullName} component by aliasing it in the CQL.
     */
    private static String projectionColumnName(Element element) {
        Column column = element.getAnnotation(Column.class);
        return column != null && !column.value().isEmpty() ? column.value() : element.getSimpleName().toString();
    }

    private static CodeBlock buildRecordMapperLambda(
            TypeElement recordType,
            ClassName resultClassName,
            ProcessingEnvironment env) {

        List<? extends RecordComponentElement> components = recordType.getRecordComponents();

        CodeBlock.Builder lambda = CodeBlock.builder();
        lambda.add("row -> new $T(", resultClassName);

        for (int i = 0; i < components.size(); i++) {
            if (i > 0) {
                lambda.add(", ");
            }
            RecordComponentElement comp = components.get(i);
            lambda.add(generateValueExtraction(projectionColumnName(comp), comp.asType()));
        }

        lambda.add(")");
        return lambda.build();
    }

    private static CodeBlock buildDtoMapperLambda(
            TypeElement dtoType,
            ClassName resultClassName,
            ProcessingEnvironment env) {

        List<VariableElement> fields = ElementFilter.fieldsIn(dtoType.getEnclosedElements())
                .stream()
                .filter(f -> !f.getModifiers().contains(Modifier.STATIC))
                .toList();

        // Plain add(...) with explicit semicolons, never addStatement: this block is
        // embedded as an argument inside the `return queryProjection(query, <lambda>)`
        // statement, and JavaPoet rejects a statement opened inside another one
        // ("statement enter $[ followed by statement enter $["). With addStatement here
        // every DTO (non-record) projection failed to generate; only records, whose
        // lambda is a single expression, ever worked.
        CodeBlock.Builder lambda = CodeBlock.builder();
        lambda.add("row -> {\n");
        lambda.indent();
        lambda.add("$T _result = new $T();\n", resultClassName, resultClassName);

        for (VariableElement field : fields) {
            String name = field.getSimpleName().toString();
            String setter = "set" + MapperUtil.capitalize(name);
            TypeMirror type = field.asType();
            CodeBlock extraction = generateValueExtraction(projectionColumnName(field), type);

            if (type.getKind().isPrimitive()) {
                lambda.add("_result.$L($L);\n", setter, extraction);
            } else {
                String varName = name + "Val";
                lambda.add("var $L = $L;\n", varName, extraction);
                lambda.beginControlFlow("if ($L != null)", varName);
                lambda.add("_result.$L($L);\n", setter, varName);
                lambda.endControlFlow();
            }
        }

        lambda.add("return _result;\n");
        lambda.unindent();
        lambda.add("}");
        return lambda.build();
    }

    private static CodeBlock generateValueExtraction(String columnName, TypeMirror type) {
        String fqcn = type.toString();

        // Primitives — no null check, use typed Row accessors
        if (type.getKind().isPrimitive()) {
            return switch (type.getKind()) {
                case INT -> CodeBlock.of("row.getInt($S)", columnName);
                case LONG -> CodeBlock.of("row.getLong($S)", columnName);
                case BOOLEAN -> CodeBlock.of("row.getBoolean($S)", columnName);
                case DOUBLE -> CodeBlock.of("row.getDouble($S)", columnName);
                case FLOAT -> CodeBlock.of("row.getFloat($S)", columnName);
                case SHORT -> CodeBlock.of("row.getShort($S)", columnName);
                case BYTE -> CodeBlock.of("row.getByte($S)", columnName);
                default -> CodeBlock.of("row.get($S, $T.class)", columnName, ClassName.bestGuess(fqcn));
            };
        }

        // Collections — the typed Row accessors, matching the entity mapper. Passing a
        // parameterized type to the generic row.get(name, Class) path is not even
        // expressible: ClassName.bestGuess("java.util.List<java.lang.String>") fails, and
        // the @Query was dropped with "not a valid name: List<java".
        if (fqcn.startsWith("java.util.List<") || fqcn.startsWith("java.util.Set<")
                || fqcn.startsWith("java.util.Map<")) {
            List<? extends TypeMirror> typeArgs = ((DeclaredType) type).getTypeArguments();
            // The accessors take a Class, so every element type has to be one — a
            // wildcard or a nested generic (List<List<String>>) has no .class and would
            // emit code that does not compile. Those fall through to the error below.
            if (typeArgs.stream().allMatch(MapperUtil::isRawClass)) {
                if (fqcn.startsWith("java.util.Map<") && typeArgs.size() == 2) {
                    return CodeBlock.of("row.getMap($S, $T.class, $T.class)", columnName,
                            TypeName.get(typeArgs.get(0)).box(), TypeName.get(typeArgs.get(1)).box());
                }
                if (typeArgs.size() == 1) {
                    String accessor = fqcn.startsWith("java.util.List<") ? "getList" : "getSet";
                    return CodeBlock.of("row.$L($S, $T.class)", accessor, columnName,
                            TypeName.get(typeArgs.get(0)).box());
                }
            }
        }

        // Anything else parameterized cannot go through row.get(name, Class) either.
        // Fail with a message that names the field instead of one naming a mangled type.
        if (fqcn.indexOf('<') >= 0) {
            throw new IllegalArgumentException("cannot read column '" + columnName + "' into the generic type "
                    + fqcn + ". Projections support List/Set/Map of a concrete element type; for anything else "
                    + "use a non-generic field or map the row yourself.");
        }

        // Object types — use generic row.get() with type class
        return switch (fqcn) {
            case "java.lang.String" ->
                CodeBlock.of("row.getString($S)", columnName);
            case "java.util.UUID" ->
                CodeBlock.of("row.getUuid($S)", columnName);
            case "java.time.Instant" ->
                CodeBlock.of("row.getInstant($S)", columnName);
            case "java.time.LocalDate" ->
                CodeBlock.of("row.getLocalDate($S)", columnName);
            case "java.time.LocalTime" ->
                CodeBlock.of("row.getLocalTime($S)", columnName);
            case "java.math.BigDecimal" ->
                CodeBlock.of("row.getBigDecimal($S)", columnName);
            case "java.math.BigInteger" ->
                CodeBlock.of("row.getBigInteger($S)", columnName);
            case "java.nio.ByteBuffer" ->
                CodeBlock.of("row.getByteBuffer($S)", columnName);
            case "java.net.InetAddress" ->
                CodeBlock.of("row.getInetAddress($S)", columnName);
            default ->
                CodeBlock.of("row.get($S, $T.class)", columnName, ClassName.bestGuess(fqcn));
        };
    }
}

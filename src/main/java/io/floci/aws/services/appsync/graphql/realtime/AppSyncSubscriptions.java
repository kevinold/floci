package io.floci.aws.services.appsync.graphql.realtime;

import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.services.appsync.GraphqlSidecarClient;
import io.floci.aws.services.appsync.GraphqlSidecarClient.DenyField;
import io.floci.aws.services.appsync.GraphqlSidecarClient.PlanResult;
import io.floci.aws.services.appsync.GraphqlSidecarClient.PlannedDirective;
import io.floci.aws.services.appsync.GraphqlSidecarClient.PlannedField;
import io.floci.aws.services.appsync.GraphqlSidecarClient.ResolveField;
import io.floci.aws.services.appsync.GraphqlSidecarClient.ResolveSpec;
import io.floci.aws.services.appsync.graphql.AppSyncErrorFormatter;
import io.floci.aws.services.appsync.graphql.AppSyncTransportException;
import io.floci.aws.services.appsync.graphql.SchemaRegistry;
import io.floci.aws.services.appsync.graphql.SidecarSchemaCompiler;
import io.floci.aws.services.appsync.graphql.auth.AppSyncAuthContext;
import io.floci.aws.services.appsync.graphql.auth.SidecarFieldAuthorizationPlanner;
import io.floci.aws.services.appsync.graphql.resolver.ResolverCallbackSessions;
import io.floci.aws.services.appsync.graphql.resolver.ResolverCallbackSessions.FieldInterceptor;
import io.floci.aws.services.appsync.graphql.resolver.ResolverInvocation;
import io.floci.aws.services.appsync.graphql.resolver.ResolverOutcome;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * The running subscriptions of every API: starting one, choosing which of them a mutation's event reaches, and
 * shaping the event to what each subscriber selected.
 *
 * <p>The GraphQL sidecar executes queries and mutations only. A subscription document therefore runs as a query
 * against its own root type: once to start, where the field's resolver decides whether the caller may subscribe and
 * which filter applies, and once for each event, where the event stands in for the resolver's result.
 */
@ApplicationScoped
public class AppSyncSubscriptions {

    private final SchemaRegistry schemaRegistry;
    private final SidecarSchemaCompiler schemaCompiler;
    private final SidecarFieldAuthorizationPlanner fieldAuthorizationPlanner;
    private final GraphqlSidecarClient sidecarClient;
    private final AppSyncErrorFormatter errorFormatter;
    private final ResolverCallbackSessions callbackSessions;
    private final ContainerReachableEndpoint reachableEndpoint;
    private final Map<String, Set<Subscription>> subscriptions = new ConcurrentHashMap<>();

    @Inject
    public AppSyncSubscriptions(SchemaRegistry schemaRegistry, SidecarSchemaCompiler schemaCompiler,
                                SidecarFieldAuthorizationPlanner fieldAuthorizationPlanner,
                                GraphqlSidecarClient sidecarClient, AppSyncErrorFormatter errorFormatter,
                                ResolverCallbackSessions callbackSessions, ContainerReachableEndpoint reachableEndpoint) {
        this.schemaRegistry = schemaRegistry;
        this.schemaCompiler = schemaCompiler;
        this.fieldAuthorizationPlanner = fieldAuthorizationPlanner;
        this.sidecarClient = sidecarClient;
        this.errorFormatter = errorFormatter;
        this.callbackSessions = callbackSessions;
        this.reachableEndpoint = reachableEndpoint;
    }

    /** One started subscription. Compared by identity: two clients may subscribe to the very same thing. */
    static final class Subscription {
        private final String apiId;
        private final String query;
        private final Map<String, Object> variables;
        private final AppSyncAuthContext auth;
        private final List<DenyField> deniedFields;
        private final ResolveField rootField;
        private final Set<String> mutations;
        private final Map<String, Object> arguments;
        private final Object filter;
        private final Consumer<Object> events;

        private Subscription(String query, Map<String, Object> variables, AppSyncAuthContext auth,
                             List<DenyField> deniedFields, PlannedField rootField, ResolverInvocation invocation,
                             Object filter, Consumer<Object> events) {
            this.apiId = invocation.apiId();
            this.query = query;
            this.variables = variables;
            this.auth = auth;
            this.deniedFields = deniedFields;
            this.rootField = new ResolveField(rootField.typeName(), rootField.fieldName());
            this.mutations = mutationsOf(rootField);
            this.arguments = invocation.arguments();
            this.filter = filter;
            this.events = events;
        }

        private boolean wants(MutationEvents.Event event) {
            return mutations.contains(event.mutationField()) && (filter != null
                    ? SubscriptionFilter.matches(filter, event.value())
                    : SubscriptionFilter.matchesArguments(arguments, event.value()));
        }
    }

    /** The GraphQL errors a subscription was refused with. */
    static final class SubscriptionRefusedException extends RuntimeException {
        private final transient List<?> errors;

        private SubscriptionRefusedException(List<?> errors) {
            super("Subscription refused: " + errors);
            this.errors = errors;
        }

        List<?> errors() {
            return errors;
        }
    }

    /**
     * Starts a subscription, or throws {@link SubscriptionRefusedException}. Runs in the API's account and Region.
     *
     * @param events receives the value of each event the subscription's filter lets through, to be given back to
     *               {@link #payload}; called on the thread of the request that ran the mutation, so it must not block
     */
    Subscription start(String query, Map<String, Object> variables, AppSyncAuthContext auth, Consumer<Object> events) {
        String apiId = auth.graphqlApi().getApiId();
        String sdl = preparedSdl(apiId);
        PlanResult plan = sidecarClient.plan(sdl, schemaCompiler.scalarKindMapping(), query, null);
        if ("QUERY".equals(plan.operationType()) || "MUTATION".equals(plan.operationType())) {
            throw refused("UnsupportedOperation", "Only subscriptions are supported over the realtime endpoint");
        }
        String rootType = schemaCompiler.subscriptionType(sdl);
        List<PlannedField> roots = plan.fields().stream().filter(field -> rootType.equals(field.typeName())).toList();
        List<DenyField> deniedFields = fieldAuthorizationPlanner.planDenyFields(plan, auth);

        List<ResolverInvocation> invocations = new CopyOnWriteArrayList<>();
        List<ResolverOutcome> outcomes = new CopyOnWriteArrayList<>();
        Map<String, Object> result = execute(sdl, rootType, query, variables, auth, deniedFields,
                roots.stream().map(field -> new ResolveField(field.typeName(), field.fieldName())).toList(),
                (invocation, resolver) -> {
                    ResolverOutcome outcome = resolver.get();
                    invocations.add(invocation);
                    outcomes.add(outcome);
                    return outcome.failed() ? outcome : new ResolverOutcome(null, null, List.of());
                });
        if (invocations.isEmpty() || outcomes.stream().anyMatch(ResolverOutcome::failed)) {
            // Invalid, not authorized, or refused by the resolver. Otherwise an error only says that the field may
            // not be null, which it is until the first event.
            if (result.get("errors") instanceof List<?> errors && !errors.isEmpty()) {
                throw new SubscriptionRefusedException(errors);
            }
            throw refused("ValidationError", "The subscription selects no subscription field");
        }
        if (invocations.size() > 1) {
            throw refused("ValidationError", "A subscription operation must have exactly one root field");
        }
        Object filter = outcomes.getFirst().subscriptionFilter();
        if (filter != null) {
            try {
                SubscriptionFilter.validate(filter);
            } catch (IllegalArgumentException e) {
                throw refused("ValidationError", e.getMessage());
            }
        }
        Subscription subscription = new Subscription(query, variables, auth, deniedFields, roots.getFirst(),
                invocations.getFirst(), filter, events);
        subscriptions.compute(apiId, (id, running) -> {
            Set<Subscription> updated = running == null ? ConcurrentHashMap.newKeySet() : running;
            updated.add(subscription);
            return updated;
        });
        return subscription;
    }

    void stop(Subscription subscription) {
        subscriptions.computeIfPresent(subscription.apiId, (id, running) -> {
            running.remove(subscription);
            return running.isEmpty() ? null : running;
        });
    }

    /** Whether anyone listens to the API, so that a mutation nobody hears of costs nothing extra. */
    public boolean hasSubscribers(String apiId) {
        return subscriptions.containsKey(apiId);
    }

    /** Hands each event to the subscriptions it is for. They send it on their own threads. */
    public void publish(String apiId, List<MutationEvents.Event> events) {
        Set<Subscription> running = subscriptions.getOrDefault(apiId, Set.of());
        for (MutationEvents.Event event : events) {
            for (Subscription subscription : running) {
                if (subscription.wants(event)) {
                    subscription.events.accept(event.value());
                }
            }
        }
    }

    /** The {@code data} and {@code errors} a subscriber receives for an event, shaped by its own selection set. */
    Map<String, Object> payload(Subscription subscription, Object event) {
        String sdl = preparedSdl(subscription.apiId);
        return execute(sdl, subscription.rootField.typeName(), subscription.query, subscription.variables,
                subscription.auth, subscription.deniedFields, List.of(subscription.rootField),
                (invocation, resolver) -> new ResolverOutcome(event, null, List.of()));
    }

    private Map<String, Object> execute(String sdl, String rootType, String query, Map<String, Object> variables,
                                        AppSyncAuthContext auth, List<DenyField> deniedFields,
                                        List<ResolveField> fields, FieldInterceptor interceptor) {
        try (ResolverCallbackSessions.Session session = callbackSessions.open(auth.graphqlApi().getApiId(),
                auth.identity(), auth.authType(), auth.accountId(), auth.region(), interceptor)) {
            return errorFormatter.format(sidecarClient.execute(schemaCompiler.withQueryRoot(sdl, rootType),
                    schemaCompiler.scalarKindMapping(), schemaCompiler.asQuery(query), variables, null, deniedFields,
                    new ResolveSpec(reachableEndpoint.baseUrl() + "/_floci/appsync/resolve", session.token(), fields, 1)));
        }
    }

    private String preparedSdl(String apiId) {
        return schemaCompiler.withDirectivesAndScalars(schemaRegistry.getSdl(apiId).orElseThrow(
                () -> new AppSyncTransportException(502, "GraphQLSchemaException", AppSyncErrorFormatter.MSG_NO_SCHEMA)));
    }

    private static Set<String> mutationsOf(PlannedField field) {
        Set<String> mutations = new HashSet<>();
        for (PlannedDirective directive : field.directives()) {
            if ("aws_subscribe".equals(directive.name()) && directive.args() instanceof Map<?, ?> args
                    && args.get("mutations") instanceof List<?> names) {
                names.forEach(name -> mutations.add(String.valueOf(name)));
            }
        }
        return mutations;
    }

    private static SubscriptionRefusedException refused(String errorType, String message) {
        return new SubscriptionRefusedException(List.of(Map.of("errorType", errorType, "message", message)));
    }
}

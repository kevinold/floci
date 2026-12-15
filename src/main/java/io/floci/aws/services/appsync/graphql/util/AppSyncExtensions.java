package io.floci.aws.services.appsync.graphql.util;

/**
 * {@code $extensions} in a mapping template. Only the subscription filter has an effect; the others are accepted, as
 * Floci has no resolver cache and does not invalidate subscriptions.
 */
public class AppSyncExtensions {

    private Object subscriptionFilter;

    public void setSubscriptionFilter(Object filter) {
        this.subscriptionFilter = filter;
    }

    public void setSubscriptionInvalidationFilter(Object filter) {
        // Accepted without effect, see the class comment.
    }

    public void invalidateSubscriptions(Object invalidation) {
        // Accepted without effect, see the class comment.
    }

    public void evictFromApiCache(String typeName, String fieldName, Object keyValues) {
        // Accepted without effect, see the class comment.
    }

    /** What the template set, or null. Not a getter, so a template has no property to read it by. */
    public Object subscriptionFilter() {
        return subscriptionFilter;
    }
}

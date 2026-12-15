package io.floci.aws.services.appsync.graphql;

import io.floci.aws.services.apigateway.SandboxedForeach;
import org.apache.velocity.context.InternalContextAdapter;
import org.apache.velocity.runtime.directive.ForeachScope;
import org.apache.velocity.runtime.parser.node.Node;

import java.io.IOException;
import java.io.Writer;

/**
 * {@code #foreach} with the {@code $velocityCount} loop counter of Velocity 1.x, the version AWS's AppSync guide
 * links to. Velocity 2 dropped it for {@code $foreach.count}, and Amplify's generated templates still use it.
 */
public class AppSyncForeach extends SandboxedForeach {

    private static final String COUNTER = "velocityCount";

    @Override
    protected void renderBlock(InternalContextAdapter context, Writer writer, Node node) throws IOException {
        setCounter(context);
        super.renderBlock(context, writer, node);
    }

    @Override
    protected void clean(InternalContextAdapter context, Object element) {
        super.clean(context, element);
        setCounter(context);
    }

    /** To the count of the loop now in scope, so an outer loop has its own again once an inner one ends. */
    private void setCounter(InternalContextAdapter context) {
        if (context.get(getScopeName()) instanceof ForeachScope loop) {
            context.put(COUNTER, loop.getCount());
        } else {
            context.remove(COUNTER);
        }
    }
}

package er.extensions.appserver;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.webobjects.appserver.WOContext;
import com.webobjects.appserver.WORequest;

import er.extensions.appserver.ajax.ERXAjaxApplication;

/**
 * A page's record of the resources added to its head lasts its whole render, also when the context gets its ID partway
 * through it, as a page rendered by a direct action does when it first makes a component action URL: a resource added
 * before that isn't added again after it
 */
public class ERXResponseRewriterPageInfoTest {

	static class App extends ERXAjaxApplication {

		@Override
		public WOContext createContextForRequest( final WORequest request ) {
			return new ERXWOContext( request );
		}
	}

	private static App app;

	@BeforeAll
	static void createApplication() {
		System.setProperty( "WOApplicationName", "App" );

		try {
			app = new App();
		}
		finally {
			System.clearProperty( "WOApplicationName" );
		}
	}

	private static WOContext context() {
		return app.createContextForRequest( app.createRequest( "GET", "/", "HTTP/1.1", Map.of(), null, null ) );
	}

	@Test
	public void aResourceAddedBeforeTheContextHasAnIDIsStillAddedAfter() {
		final WOContext context = context();
		assertNull( context.contextID(), "no ID yet, as on a page rendered by a direct action before its first component action URL" );

		ERXResponseRewriter.resourceAddedToHead( context, "AjaxSlim", "before-id.js" );
		context._incrementContextID();
		assertNotNull( context.contextID() );

		assertTrue( ERXResponseRewriter.isResourceAddedToHead( context, "AjaxSlim", "before-id.js" ) );
	}

	@Test
	public void theSamePageRenderedInALaterRequestStartsAfresh() {
		final WOContext first = context();
		first._incrementContextID();
		ERXResponseRewriter.resourceAddedToHead( first, "AjaxSlim", "earlier-render.js" );

		// Another request for the same page (here both contexts have none), with a different context ID
		final WOContext later = context();
		later._incrementContextID();
		later._incrementContextID();

		assertFalse( first.contextID().equals( later.contextID() ), "the test needs two different IDs" );
		assertFalse( ERXResponseRewriter.isResourceAddedToHead( later, "AjaxSlim", "earlier-render.js" ) );
	}
}

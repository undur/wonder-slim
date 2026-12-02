package er.extensions.appserver;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.webobjects.appserver.WOActionResults;
import com.webobjects.appserver.WOContext;
import com.webobjects.appserver.WODirectAction;
import com.webobjects.appserver.WORequest;
import com.webobjects.appserver.WOResponse;
import com.webobjects.appserver.WOSession;
import com.webobjects.appserver.WOSessionStore;
import com.webobjects.foundation._NSThreadsafeMutableDictionary;
import com.webobjects.foundation._NSUtilities;

import er.extensions.internal.ERXSessionKeepAlive;
import er.extensions.routes.ERXRoutingApplication;
import er.extensions.routes.RouteRequestHandler;

/**
 * A direct action or route that doesn't use the session its request carries keeps it alive without checking it out,
 * so it doesn't wait for another request of the same browser holding the session (#90). A request that uses the
 * session checks it out and waits its turn, as always.
 */
public class SessionKeepAliveTest {

	/**
	 * An application whose contexts are ERXWOContexts and whose direct actions go through ERXDirectActionRequestHandler,
	 * as ERXApplication's do, counting the sessions it restores
	 */
	static class App extends ERXRoutingApplication {

		final AtomicInteger restores = new AtomicInteger();

		App() {
			registerRequestHandler( new ERXDirectActionRequestHandler(), directActionRequestHandlerKey() );
		}

		@Override
		public WOContext createContextForRequest( final WORequest request ) {
			return new ERXWOContext( request );
		}

		@Override
		public WOSession restoreSessionWithID( final String sessionID, final WOContext context ) {
			restores.incrementAndGet();
			return super.restoreSessionWithID( sessionID, context );
		}
	}

	/**
	 * The direct actions requested: one that doesn't touch the session, and one that does
	 */
	public static class KeepAliveAction extends WODirectAction {

		public KeepAliveAction( final WORequest request ) {
			super( request );
		}

		public WOActionResults freeAction() {
			final WOResponse response = new WOResponse();
			response.setContent( "free" );
			return response;
		}

		public WOActionResults usingAction() {
			final WOResponse response = new WOResponse();
			response.setContent( "using " + session().sessionID() );
			return response;
		}
	}

	private static App app;
	private static String sessionID;
	private static ExecutorService executor;

	@BeforeAll
	static void createApplicationAndSession() {
		System.setProperty( "WOApplicationName", "App" );

		try {
			app = new App();
		}
		finally {
			System.clearProperty( "WOApplicationName" );
		}

		_NSUtilities.setClassForName( KeepAliveAction.class, "KeepAliveAction" );
		executor = Executors.newCachedThreadPool();

		// A live session, checked back into the store as at the end of the request that created it
		final WOContext context = app.createContextForRequest( request( "free", null ) );
		sessionID = context.session().sessionID();
		app.saveSessionForContext( context );
	}

	@AfterAll
	static void stopExecutor() {
		executor.shutdownNow();
	}

	@BeforeEach
	void internalsAreThere() {
		assertTrue( ERXSessionKeepAlive.isAvailable(), "WebObjects' session store internals have changed, see ERXSessionKeepAlive" );
	}

	private static WORequest request( final String action, final String sessionID ) {
		final Map<String, List<String>> headers = sessionID == null ? Map.of() : Map.of( "cookie", List.of( "wosid=" + sessionID ) );
		return app.createRequest( "GET", "/cgi-bin/WebObjects/App.woa/wa/KeepAliveAction/" + action, "HTTP/1.1", headers, null, null );
	}

	private static Future<WOResponse> dispatchInBackground( final String action ) {
		return executor.submit( () -> app.dispatchRequest( request( action, sessionID ) ) );
	}

	/**
	 * @return A context holding the session checked out, as a request using it does until it's done
	 */
	private static WOContext checkOutSession() {
		final WORequest request = request( "using", sessionID );
		final ERXWOContext context = (ERXWOContext)app.createContextForRequest( request );
		context._setRequestSessionID( request.sessionID() );
		assertNotNull( context.existingSession() );
		return context;
	}

	@Test
	public void aDirectActionNotUsingTheSessionDoesntWaitForIt() throws Exception {
		final WOContext holder = checkOutSession();

		try {
			final WOResponse response = dispatchInBackground( "free" ).get( 2, TimeUnit.SECONDS );
			assertEquals( "free", response.contentString() );
		}
		finally {
			app.saveSessionForContext( holder );
		}
	}

	@Test
	public void aDirectActionUsingTheSessionWaitsItsTurn() throws Exception {
		final WOContext holder = checkOutSession();
		final Future<WOResponse> using;

		try {
			using = dispatchInBackground( "using" );
			assertThrows( TimeoutException.class, () -> using.get( 1, TimeUnit.SECONDS ), "waits while another request holds the session" );
		}
		finally {
			app.saveSessionForContext( holder );
		}

		assertEquals( "using " + sessionID, using.get( 2, TimeUnit.SECONDS ).contentString() );
	}

	@Test
	public void aDirectActionNotUsingTheSessionKeepsItAliveWithoutRestoringIt() throws Exception {
		setExpiry( 30 );
		final int restoresBefore = app.restores.get();

		assertEquals( "free", dispatchInBackground( "free" ).get( 5, TimeUnit.SECONDS ).contentString() );

		assertEquals( restoresBefore, app.restores.get(), "not restored" );
		final long inAMinute = System.currentTimeMillis() / 1000 + 60;
		assertTrue( expiry() > inAMinute, "the session's timeout started anew" );
	}

	@Test
	public void aRouteNotUsingTheSessionKeepsItAliveWithoutRestoringIt() {
		setExpiry( 30 );
		final WORequest request = request( "free", sessionID );
		final ERXWOContext context = (ERXWOContext)app.createContextForRequest( request );
		context._setRequestSessionID( request.sessionID() );
		final int restoresBefore = app.restores.get();

		try {
			// What WODirectActionRequestHandler does when the route's action is done
			new RouteRequestHandler()._putComponentsToSleepInContext( context );
			assertFalse( context.hasSession(), "nothing to check in" );

			assertEquals( restoresBefore, app.restores.get(), "not restored" );
			assertTrue( expiry() > System.currentTimeMillis() / 1000 + 60, "the session's timeout started anew" );
		}
		finally {
			// Checked out by the question above if it wasn't kept alive, so the other tests don't wait for it forever
			if( context._session() != null ) {
				app.saveSessionForContext( context );
			}
		}
	}

	@Test
	public void beforeTheActionIsDoneTheSessionIsThereForWhatAsksForIt() {
		final WOContext holder = checkOutSession();

		try {
			assertTrue( holder.hasSession() );
			assertEquals( sessionID, holder.session().sessionID() );
		}
		finally {
			app.saveSessionForContext( holder );
		}
	}

	@Test
	public void anUnknownSessionIsNotKeptAlive() throws Exception {
		assertEquals( "free", executor.submit( () -> app.dispatchRequest( request( "free", null ) ) ).get( 5, TimeUnit.SECONDS ).contentString() );
		assertFalse( ERXSessionKeepAlive.touch( "NoSuchSession" ) );
	}

	/**
	 * The session's expiry in the store, in seconds
	 */
	private static int expiry() {
		try {
			final Object entry = entry();
			final Field expiry = entry.getClass().getDeclaredField( "expiryTime" );
			expiry.setAccessible( true );
			return expiry.getInt( entry );
		}
		catch( ReflectiveOperationException e ) {
			throw new IllegalStateException( e );
		}
	}

	/**
	 * Sets the session's expiry in the store to the given number of seconds from now
	 */
	private static void setExpiry( final int seconds ) {
		try {
			final Object entry = entry();
			final Field expiry = entry.getClass().getDeclaredField( "expiryTime" );
			expiry.setAccessible( true );
			expiry.setInt( entry, (int)(System.currentTimeMillis() / 1000) + seconds );
		}
		catch( ReflectiveOperationException e ) {
			throw new IllegalStateException( e );
		}
	}

	private static Object entry() throws ReflectiveOperationException {
		final Field entries = WOSessionStore.class.getDeclaredField( "_timeoutEntries" );
		entries.setAccessible( true );
		return ((_NSThreadsafeMutableDictionary<?, ?>)entries.get( app.sessionStore() )).objectForKey( sessionID );
	}
}

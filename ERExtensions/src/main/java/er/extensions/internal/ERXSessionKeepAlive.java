package er.extensions.internal;

import java.lang.reflect.Field;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.webobjects.appserver.WOApplication;
import com.webobjects.appserver.WOSession;
import com.webobjects.appserver.WOSessionStore;
import com.webobjects.appserver._private.WOServerSessionStore;
import com.webobjects.foundation._NSThreadsafeMutableDictionary;

/**
 * Keeps a session alive without checking it out (#90).
 *
 * A direct action or route request carrying a session cookie used to restore the session at the end of the request,
 * only to check it back in, so its timeout started again. The restore is a check-out, so the request waited for any
 * other request of the same browser holding the session, although it never used it. A page loading many route-served
 * images or documents had them served one at a time.
 *
 * The session store keeps, for each session, whether it's checked out and when it expires. Checking a session in sets
 * its expiry to its timeout from now. This does the same to the expiry alone: the session isn't loaded, saved or
 * checked out, and no request waits for it. A session checked out by another request is left alone, since it can't
 * expire while it's checked out, and its check-in starts its timeout anew.
 *
 * Only WebObjects' own session store (WOServerSessionStore) keeps its sessions where they can be looked up without
 * a check-out. With another store, or if WebObjects' internals aren't as expected, nothing is done and the request
 * restores the session as before.
 */

public class ERXSessionKeepAlive {

	private static final Logger logger = LoggerFactory.getLogger( ERXSessionKeepAlive.class );

	/**
	 * The store's per-session entries, keyed by session ID, and the entries' fields. Null if they can't be reached.
	 */
	private static final Field _entries;
	private static final Field _checkedOut;
	private static final Field _expiryTime;

	static {
		Field entries = null;
		Field checkedOut = null;
		Field expiryTime = null;

		try {
			entries = WOSessionStore.class.getDeclaredField( "_timeoutEntries" );
			entries.setAccessible( true );

			final Class<?> entryClass = Class.forName( WOSessionStore.class.getName() + "$TimeoutEntry" );
			checkedOut = entryClass.getDeclaredField( "checkedOut" );
			checkedOut.setAccessible( true );
			expiryTime = entryClass.getDeclaredField( "expiryTime" );
			expiryTime.setAccessible( true );
		}
		catch( ReflectiveOperationException | RuntimeException e ) {
			logger.warn( "Can't keep sessions alive without checking them out, so direct actions and routes restore the session they carry, as before", e );
			entries = null;
		}

		_entries = entries;
		_checkedOut = checkedOut;
		_expiryTime = expiryTime;
	}

	/**
	 * @return true if the internals this needs are there
	 */
	public static boolean isAvailable() {
		return _entries != null;
	}

	/**
	 * Starts the session's timeout anew, as checking it in would, without checking it out
	 *
	 * @return true if done (or not needed, the session being checked out by another request), false if the session
	 *         can't be kept alive this way and should be restored and checked in as before
	 */
	public static boolean touch( final String sessionID ) {

		if( !isAvailable() || sessionID == null ) {
			return false;
		}

		final WOSessionStore store = WOApplication.application().sessionStore();

		if( store.getClass() != WOServerSessionStore.class ) {
			return false;
		}

		// A plain lookup in WOServerSessionStore, no check-out
		final WOSession session = store.restoreSessionWithID( sessionID, null );

		if( session == null ) {
			return false;
		}

		try {
			final Object entry = ((_NSThreadsafeMutableDictionary<?, ?>)_entries.get( store )).objectForKey( sessionID );

			if( entry == null ) {
				return false;
			}

			// The store locks the entry for check-out, check-in and expiry, only ever briefly
			synchronized( entry ) {
				final int expiry = _expiryTime.getInt( entry );

				// 0: the session is being removed
				if( expiry == 0 ) {
					return false;
				}

				if( !_checkedOut.getBoolean( entry ) ) {
					final int renewed = (int)((System.currentTimeMillis() + session.timeOutMillis()) / 1000);
					_expiryTime.setInt( entry, Math.max( expiry, renewed ) );
				}
			}

			return true;
		}
		catch( ReflectiveOperationException | RuntimeException e ) {
			logger.warn( "Couldn't keep session {} alive without checking it out, so it's restored as before", sessionID, e );
			return false;
		}
	}
}

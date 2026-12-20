package er.extensions.logging.logback;

import ch.qos.logback.classic.pattern.MessageConverter;
import ch.qos.logback.classic.spi.ILoggingEvent;

import er.extensions.logging.ERXSQLHighlighting;

/**
 * The message, with the SQL Cayenne logs coloured (see {@link ERXSQLHighlighting}). Used for {@code %m} by the console
 * {@link ERXLogbackLoggingBackend} sets up, in development.
 */

public class ERXSQLMessageConverter extends MessageConverter {

	@Override
	public String convert( final ILoggingEvent event ) {
		final String message = super.convert( event );
		return ERXSQLHighlighting.isSQLLogger( event.getLoggerName() ) ? ERXSQLHighlighting.highlight( message ) : message;
	}
}

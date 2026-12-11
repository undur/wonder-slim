package er.extensions.components.additions;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.webobjects.appserver.WOApplication;
import com.webobjects.appserver.WOAssociation;
import com.webobjects.appserver.WOComponent;
import com.webobjects.appserver.WOContext;
import com.webobjects.appserver.WODynamicElement;
import com.webobjects.appserver.WOElement;
import com.webobjects.appserver.WOResponse;
import com.webobjects.foundation.NSDictionary;
import com.webobjects.foundation.NSMutableDictionary;

import er.extensions.appserver.ERXApplication;

/**
 * Hákarl, wonder-slim's mark (the Greenland shark, cured into hákarl), drawn inline in one of its moods. Written as
 * {@code <wo:ERXHakarl mood="lost" />}. Used on the pages a developer sees, so it renders nothing outside development.
 *
 * The drawings are the SVG files in ERExtensions' web server resources, in {@code hakarl/}: the mark in its versions
 * and the moods. They're inlined rather than linked, so a page showing one (an error page, say) doesn't depend on a
 * second request. Every other binding is rendered as an attribute of the {@code <svg>} tag ({@code class},
 * {@code style}, {@code width} …).
 *
 * Instances are shared across requests, so this holds only its associations; the drawings are read once and kept.
 */

public class ERXHakarl extends WODynamicElement {

	/**
	 * The drawings, each the name of an SVG file in {@code hakarl/}: the mark in its versions, then the moods
	 */
	public static final List<String> MOODS = List.of(
			"mark", "mark-on-dark", "mono", "badge", "head",
			"welcome", "skal", "circling", "curing", "barnacled", "startled", "hooked", "reek", "belly-up", "lost", "guarding", "frozen", "deep" );

	private static final Logger logger = LoggerFactory.getLogger( ERXHakarl.class );

	/**
	 * The drawings read so far; an empty string for one that couldn't be read, so it's looked for and logged once
	 */
	private static final Map<String, String> _drawings = new ConcurrentHashMap<>();

	private final WOAssociation _mood;

	/**
	 * Every association but {@code mood}, rendered as attributes of the {@code <svg>} tag
	 */
	private final NSDictionary<String, WOAssociation> _attributes;

	public ERXHakarl( final String name, final NSDictionary<String, WOAssociation> associations, final WOElement template ) {
		super( name, associations, template );

		_mood = associations.objectForKey( "mood" );

		if( _mood == null ) {
			throw new IllegalArgumentException( "<ERXHakarl> needs a mood, one of " + MOODS );
		}

		final NSMutableDictionary<String, WOAssociation> attributes = associations.mutableClone();
		attributes.removeObjectForKey( "mood" );
		_attributes = attributes.immutableClone();
	}

	@Override
	public void appendToResponse( final WOResponse response, final WOContext context ) {

		if( !ERXApplication.isDevelopmentModeSafe() ) {
			return;
		}

		final WOComponent component = context.component();
		final String drawing = drawing( (String)_mood.valueInComponent( component ) );

		// A drawing that couldn't be read isn't worth breaking the page for (an error page, often)
		if( drawing.isEmpty() ) {
			return;
		}

		// The attributes go into the <svg> tag, just before it closes
		final int tagEnd = drawing.indexOf( '>' );
		response.appendContentString( drawing.substring( 0, tagEnd ) );

		for( final String attributeName : _attributes.allKeys() ) {
			final Object value = _attributes.objectForKey( attributeName ).valueInComponent( component );

			if( value != null ) {
				response._appendTagAttributeAndValue( attributeName, value.toString(), true );
			}
		}

		response.appendContentString( drawing.substring( tagEnd ) );
	}

	/**
	 * @return The SVG of the given mood, one of {@link #MOODS}; empty if it couldn't be read (which is logged)
	 * @throws IllegalArgumentException for a mood there's no drawing of
	 */
	public static String drawing( final String mood ) {

		if( !MOODS.contains( mood ) ) {
			throw new IllegalArgumentException( "No hákarl in the mood '" + mood + "'. The moods are " + MOODS );
		}

		return _drawings.computeIfAbsent( mood, ERXHakarl::read );
	}

	/**
	 * @return The drawing, from ERExtensions' jar when it is one, otherwise from its project through the resource manager
	 *         (in development, ERExtensions open in the workspace); empty if it's in neither
	 */
	private static String read( final String mood ) {
		final String path = "hakarl/" + mood + ".svg";
		URL url = ERXHakarl.class.getResource( "/WebServerResources/" + path );

		if( url == null ) {
			url = WOApplication.application().resourceManager().pathURLForResourceNamed( path, "ERExtensions", null );
		}

		if( url == null ) {
			logger.warn( "The drawing of the hákarl mood '{}' is missing from ERExtensions ({}), so it's not shown", mood, path );
			return "";
		}

		try( InputStream stream = url.openStream() ) {
			return new String( stream.readAllBytes(), StandardCharsets.UTF_8 );
		}
		catch( IOException e ) {
			logger.warn( "Couldn't read the drawing of the hákarl mood '{}' from {}, so it's not shown", mood, url, e );
			return "";
		}
	}
}

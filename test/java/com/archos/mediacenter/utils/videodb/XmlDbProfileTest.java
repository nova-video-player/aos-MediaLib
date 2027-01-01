package com.archos.mediacenter.utils.videodb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import android.app.Application;
import android.net.Uri;

import androidx.test.core.app.ApplicationProvider;

import com.archos.environment.ArchosUtils;
import com.archos.filecorelibrary.MetaFile2;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.xml.sax.InputSource;
import org.xml.sax.XMLReader;
import org.xml.sax.helpers.XMLReaderFactory;

import java.io.StringReader;
import java.io.StringWriter;
import java.util.Arrays;
import java.util.List;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, manifest = Config.NONE, application = Application.class)
public class XmlDbProfileTest {

    @Before
    public void setUp() {
        ArchosUtils.setGlobalContext(ApplicationProvider.getApplicationContext());
        XmlDb.setProfile(null);
    }

    @After
    public void tearDown() {
        XmlDb.setProfile(null);
    }

    @Test
    public void sanitizeProfileNormalizesAccentsWhitespaceAndUnsafeChars() {
        assertNull(XmlDb.sanitizeProfile(null));
        assertNull(XmlDb.sanitizeProfile(""));
        assertNull(XmlDb.sanitizeProfile("   "));
        assertNull(XmlDb.sanitizeProfile("..."));
        assertNull(XmlDb.sanitizeProfile(" / . "));
        assertEquals("Jose", XmlDb.sanitizeProfile("  José  "));
        assertEquals("user_name_tv", XmlDb.sanitizeProfile("user.name/tv"));
    }

    @Test
    public void profileScopesXmlFilenameAndIsolatesOtherProfiles() {
        XmlDb.setProfile("jose");

        Uri videoUri = Uri.parse("smb://server/movies/Gravity.mkv");
        MetaFile2 joseFile = mockMetaFile(".Gravity.mkv.archos.42.resume.jose.xml", "smb://server/movies/.Gravity.mkv.archos.42.resume.jose.xml");
        MetaFile2 anaFile = mockMetaFile(".Gravity.mkv.archos.80.resume.ana.xml", "smb://server/movies/.Gravity.mkv.archos.80.resume.ana.xml");
        MetaFile2 sharedFile = mockMetaFile(".Gravity.mkv.15.archos.resume.xml", "smb://server/movies/.Gravity.mkv.15.archos.resume.xml");

        assertTrue(XmlDb.isResumeDbFileName(joseFile.getName()));
        assertFalse(XmlDb.isResumeDbFileName(anaFile.getName()));
        assertFalse(XmlDb.isResumeDbFileName(sharedFile.getName()));

        List<MetaFile2> candidates = Arrays.asList(anaFile, sharedFile, joseFile);
        List<MetaFile2> matched = XmlDb.extractAssociatedWithUriDbXmlMetafileFromList(candidates, videoUri);
        assertEquals(1, matched.size());
        assertEquals(".Gravity.mkv.archos.42.resume.jose.xml", matched.get(0).getName());

        assertEquals(42, XmlDb.extractResumePointForSpecificVideoFileFromListOfFiles(candidates, videoUri));
        assertEquals("Gravity.mkv", XmlDb.extractVideoFileNameFromNFOFileName(joseFile.getName()));
        assertNull(XmlDb.extractVideoFileNameFromNFOFileName(anaFile.getName()));
        assertNull(XmlDb.extractVideoFileNameFromNFOFileName(sharedFile.getName()));

        VideoDbInfo parsedInfo = XmlDb.extractBasicVideoInfoFromXmlFileName(joseFile.getUri());
        assertNotNull(parsedInfo);
        assertEquals(42, parsedInfo.resume);
        assertEquals("smb://server/movies/Gravity.mkv", parsedInfo.uri.toString());
        assertNull(XmlDb.extractBasicVideoInfoFromXmlFileName(anaFile.getUri()));
        assertNull(XmlDb.extractBasicVideoInfoFromXmlFileName(sharedFile.getUri()));
    }

    @Test
    public void emptyProfileUsesClassicFilenameAndIgnoresProfiledFiles() {
        XmlDb.setProfile("");

        Uri videoUri = Uri.parse("smb://server/movies/Gravity.mkv");
        MetaFile2 joseFile = mockMetaFile(".Gravity.mkv.archos.42.resume.jose.xml", "smb://server/movies/.Gravity.mkv.archos.42.resume.jose.xml");
        MetaFile2 sharedFile = mockMetaFile(".Gravity.mkv.15.archos.resume.xml", "smb://server/movies/.Gravity.mkv.15.archos.resume.xml");

        assertFalse(XmlDb.isResumeDbFileName(joseFile.getName()));
        assertTrue(XmlDb.isResumeDbFileName(sharedFile.getName()));

        List<MetaFile2> candidates = Arrays.asList(joseFile, sharedFile);
        List<MetaFile2> matched = XmlDb.extractAssociatedWithUriDbXmlMetafileFromList(candidates, videoUri);
        assertEquals(1, matched.size());
        assertEquals(".Gravity.mkv.15.archos.resume.xml", matched.get(0).getName());
        assertEquals(15, XmlDb.extractResumePointForSpecificVideoFileFromListOfFiles(candidates, videoUri));

        assertNull("Classic mode must not parse profiled XML filename", XmlDb.extractBasicVideoInfoFromXmlFileName(joseFile.getUri()));
        assertNull("Classic mode must not extract video name from profiled XML", XmlDb.extractVideoFileNameFromNFOFileName(joseFile.getName()));
        assertNotNull(XmlDb.extractBasicVideoInfoFromXmlFileName(sharedFile.getUri()));
    }

    @Test
    public void writeAndParseXmlPersistsProfileAndRejectsNullOrMismatchedProfiles() throws Exception {
        VideoDbInfo entry = new VideoDbInfo(Uri.parse("smb://server/movies/Gravity.mkv"));
        entry.duration = 100_000;
        entry.resume = 50_000;
        entry.lastTimePlayed = 1700000000L;

        XmlDb.setProfile("jose");
        Uri expectedXmlUri = XmlDb.getXmlPath(entry);
        assertNotNull(expectedXmlUri);
        assertEquals(".Gravity.mkv.archos.50.resume.jose.xml", expectedXmlUri.getLastPathSegment());

        StringWriter writer = new StringWriter();
        writer.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        writer.append("<network_database>\n");
        XmlDb.writeXmlEntry(writer, entry);
        writer.append("</network_database>\n");
        String joseXmlContent = writer.toString();
        assertTrue("XML should contain <profile>jose</profile>", joseXmlContent.contains("<profile>jose</profile>"));

        XMLReader parser = XMLReaderFactory.createXMLReader("org.xmlpull.v1.sax2.Driver");

        // Matching profile succeeds
        XmlDb.ContentHandler joseHandler = new XmlDb.ContentHandler(expectedXmlUri);
        parser.setContentHandler(joseHandler);
        parser.parse(new InputSource(new StringReader(joseXmlContent)));
        VideoDbInfo parsedForJose = joseHandler.getResult();
        assertNotNull(parsedForJose);
        assertEquals(50_000, parsedForJose.resume);

        // Different profile rejects
        XmlDb.setProfile("ana");
        XmlDb.ContentHandler anaHandler = new XmlDb.ContentHandler(expectedXmlUri);
        parser.setContentHandler(anaHandler);
        parser.parse(new InputSource(new StringReader(joseXmlContent)));
        assertNull("Another profile must not accept jose's XML entry", anaHandler.getResult());

        // Classic (null) profile rejects jose's XML
        XmlDb.setProfile(null);
        XmlDb.ContentHandler nullHandler = new XmlDb.ContentHandler(expectedXmlUri);
        parser.setContentHandler(nullHandler);
        parser.parse(new InputSource(new StringReader(joseXmlContent)));
        assertNull("Classic profile must not accept jose's XML entry", nullHandler.getResult());

        // Classic XML (without <profile>) succeeds for null profile, rejected for jose
        StringWriter classicWriter = new StringWriter();
        classicWriter.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        classicWriter.append("<network_database>\n");
        XmlDb.writeXmlEntry(classicWriter, entry);
        classicWriter.append("</network_database>\n");
        String classicXmlContent = classicWriter.toString();
        assertFalse(classicXmlContent.contains("<profile>"));

        XmlDb.setProfile("jose");
        XmlDb.ContentHandler joseClassicHandler = new XmlDb.ContentHandler(XmlDb.getXmlPath(entry, null));
        parser.setContentHandler(joseClassicHandler);
        parser.parse(new InputSource(new StringReader(classicXmlContent)));
        assertNull("Profiled user must not accept unprofiled XML entry", joseClassicHandler.getResult());
    }

    @Test
    public void staleGenerationDiscardsParseResultAndDoesNotPolluteCache() throws Exception {
        VideoDbInfo entry = new VideoDbInfo(Uri.parse("smb://server/movies/Gravity.mkv"));
        entry.duration = 100_000;
        entry.resume = 50_000;

        XmlDb.setProfile("jose");
        int staleGen = XmlDb.getProfileGeneration();
        Uri joseXmlUri = XmlDb.getXmlPath(entry, "jose");

        StringWriter writer = new StringWriter();
        writer.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        writer.append("<network_database>\n");
        XmlDb.writeXmlEntry(writer, entry, "jose");
        writer.append("</network_database>\n");

        // User switches profile while parse was in flight
        XmlDb.setProfile("ana");

        XmlDb.ContentHandler staleHandler = new XmlDb.ContentHandler(joseXmlUri, "jose", staleGen);
        XMLReader parser = XMLReaderFactory.createXMLReader("org.xmlpull.v1.sax2.Driver");
        parser.setContentHandler(staleHandler);
        parser.parse(new InputSource(new StringReader(writer.toString())));

        assertNull("Stale generation result must be discarded", staleHandler.getResult());
        assertNull("Stale generation must not populate sRemoteCache", XmlDb.getEntry(entry.uri));
    }

    private static MetaFile2 mockMetaFile(String name, String uriString) {
        MetaFile2 mf = mock(MetaFile2.class);
        when(mf.getName()).thenReturn(name);
        when(mf.getUri()).thenReturn(Uri.parse(uriString));
        return mf;
    }
}

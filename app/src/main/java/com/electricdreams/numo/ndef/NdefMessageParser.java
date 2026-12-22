package com.electricdreams.numo.ndef;

import android.util.Log;
import org.cashudevkit.Token;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Parses received NDEF messages and extracts text, JSON MIME, URI, or legacy binary token content.
 */
public class NdefMessageParser {
    private static final String TAG = "NdefMessageParser";
    
    private final NdefProcessor.NdefMessageCallback callback;
    
    public NdefMessageParser(NdefProcessor.NdefMessageCallback callback) {
        this.callback = callback;
    }
    
    /**
     * Process a received NDEF message
     */
    public void processReceivedNdefMessage(byte[] ndefData, boolean processIncomingMessages) {
        Log.i(TAG, "Processing received NDEF message, process flag: " + processIncomingMessages);
        
        // Skip processing if we're not supposed to process incoming messages
        if (!processIncomingMessages) {
            Log.i(TAG, "Ignoring incoming NDEF message because processIncomingMessages is false");
            return;
        }
        
        Log.i(TAG, "Hex dump: " + NdefUtils.bytesToHex(Arrays.copyOfRange(ndefData, 0, Math.min(ndefData.length, 100))));
        
        int offset = 0;
        int totalLength = 0;
        
        // Detect framing:
        // Type 4: first two bytes form the NDEF file length
        if (ndefData.length >= 2) {
            Log.i(TAG, "Type 4 style NDEF");
            totalLength = ((ndefData[0] & 0xFF) << 8) | (ndefData[1] & 0xFF);
            Log.i(TAG, "NDEF message total length from header: " + totalLength);
            
            // Validate message length - don't process empty or very short messages
            if (totalLength <= 0) {
                Log.e(TAG, "Invalid NDEF data - zero or negative length in header, ignoring message");
                return;
            }
            
            // Ensure we have enough data
            if (totalLength + 2 > ndefData.length) {
                Log.e(TAG, "Incomplete NDEF data - header specifies " + totalLength + 
                      " bytes but we only have " + (ndefData.length - 2) + " bytes of payload");
                return;
            }
            
            offset = 2;
        } else {
            Log.e(TAG, "Invalid NDEF data - length less than 2 bytes");
            return;
        }
        
        try {
            parseNdefRecord(ndefData, offset);
        } catch (Exception e) {
            Log.e(TAG, "Error extracting data from NDEF message: " + e.getMessage(), e);
        }
    }
    
    /**
     * Parse an NDEF record starting at the given offset.
     * Parse an NDEF record starting at the given offset
     */
    private void parseNdefRecord(byte[] ndefData, int offset) {
        if (offset >= ndefData.length) {
            Log.e(TAG, "Invalid offset beyond data length");
            return;
        }
        
        // Read record header starting at offset
        byte header = ndefData[offset];
        Log.i(TAG, "NDEF header byte: 0x" + String.format("%02X", header));
        
        if (offset + 1 >= ndefData.length) {
            Log.e(TAG, "Invalid data - can't read type length");
            return;
        }
        
        int typeLength = ndefData[offset + 1] & 0xFF;
        Log.i(TAG, "NDEF type length: " + typeLength);
        
        // Additional validation for type length
        if (typeLength <= 0) {
            Log.e(TAG, "Invalid type length: " + typeLength);
            return;
        }
        
        // Determine payload length field size based on the SR flag (0x10)
        int payloadLength;
        int cursor;
        
        // Check SR (Short Record) and IL (ID Length) flags
        boolean isShortRecord = (header & NdefConstants.SHORT_RECORD_FLAG) != 0;
        boolean hasIdLength = (header & NdefConstants.ID_LENGTH_FLAG) != 0;
        Log.i(TAG, "Is short record: " + isShortRecord + ", has ID length: " + hasIdLength);
        
        if (isShortRecord) { // Short record: 1 byte payload length
            if (offset + 2 >= ndefData.length) {
                Log.e(TAG, "Invalid data - can't read short record payload length");
                return;
            }
            
            payloadLength = ndefData[offset + 2] & 0xFF;
            cursor = offset + 3;
            Log.i(TAG, "Short record payload length: " + payloadLength);
        } else { // Normal record: payload length is 4 bytes
            if (offset + 5 >= ndefData.length) {
                Log.e(TAG, "Invalid data - can't read normal record payload length");
                return;
            }
            
            payloadLength = ((ndefData[offset + 2] & 0xFF) << 24) |
                    ((ndefData[offset + 3] & 0xFF) << 16) |
                    ((ndefData[offset + 4] & 0xFF) << 8) |
                    (ndefData[offset + 5] & 0xFF);
            cursor = offset + 6;
            Log.i(TAG, "Normal record payload length: " + payloadLength);
        }
        
        // Validate payload length
        if (payloadLength <= 0) {
            Log.e(TAG, "Invalid payload length: " + payloadLength);
            return;
        }

        // Read optional ID length field when IL flag is set
        int idLength = 0;
        if (hasIdLength) {
            if (cursor >= ndefData.length) {
                Log.e(TAG, "Invalid data - can't read ID length");
                return;
            }
            idLength = ndefData[cursor] & 0xFF;
            cursor++;
            Log.i(TAG, "NDEF ID length: " + idLength);
        }

        int typeFieldStart = cursor;
        
        // Safety check for typeFieldStart
        if (typeFieldStart >= ndefData.length) {
            Log.e(TAG, "Invalid typeFieldStart beyond data length");
            return;
        }
        
        // Check TNF (Type Name Format)
        int tnf = header & NdefConstants.TNF_MASK;
        Log.i(TAG, "TNF: " + tnf);
        
        // Check if we have a valid type field
        if (typeFieldStart + typeLength > ndefData.length) {
            Log.e(TAG, "Type field extends beyond data bounds");
            return;
        }
        
        // Get the record type
        byte[] typeField = Arrays.copyOfRange(ndefData, typeFieldStart, typeFieldStart + typeLength);
        String typeStr = new String(typeField, StandardCharsets.US_ASCII);
        Log.i(TAG, "Record type: " + typeStr + " (hex: " + NdefUtils.bytesToHex(typeField) + ")");
        
        // For text records, verify the record type is "T" (0x54) and TNF is well-known
        // For URI records, verify the record type is "U" (0x55) and TNF is well-known
        boolean isTextRecord =
                (tnf == NdefConstants.TNF_WELL_KNOWN &&
                 typeLength == 1 &&
                 ndefData[typeFieldStart] == NdefConstants.TEXT_RECORD_TYPE);

        boolean isUriRecord =
                (tnf == NdefConstants.TNF_WELL_KNOWN &&
                 typeLength == 1 &&
                 ndefData[typeFieldStart] == NdefConstants.URI_RECORD_TYPE);

        // NUT-18 PaymentRequestPayload JSON can be carried in an application/json MIME record
        boolean isJsonMimeRecord =
                (tnf == NdefConstants.TNF_MIME_MEDIA && isJsonMimeType(typeStr));

        // Legacy binary-encoded Cashu tokens are transported as application/octet-stream MIME records
        boolean isCashuBinaryMimeRecord =
                (tnf == NdefConstants.TNF_MIME_MEDIA &&
                 typeStr.equalsIgnoreCase(NdefConstants.CASHU_BINARY_MIME_TYPE));

        Log.i(TAG, "Is Text Record: " + isTextRecord);
        Log.i(TAG, "Is JSON MIME Record: " + isJsonMimeRecord);
        Log.i(TAG, "Is URI Record: " + isUriRecord);
        Log.i(TAG, "Is Cashu Binary MIME Record: " + isCashuBinaryMimeRecord);

        if (!isTextRecord && !isJsonMimeRecord && !isUriRecord && !isCashuBinaryMimeRecord) {
            Log.w(TAG, "NDEF message is not Text, JSON MIME, URI, or Cashu Binary MIME. Type: " +
                  NdefUtils.bytesToHex(typeField) + ", returning");
            return;
        }
        
        // Payload starts immediately after the type field (and optional ID field)
        int payloadStart = typeFieldStart + typeLength + idLength;
        Log.i(TAG, "Payload start position: " + payloadStart);
        
        if (payloadStart >= ndefData.length) {
            Log.e(TAG, "Payload start index out of bounds, returning");
            return;
        }
        
        if (payloadLength > ndefData.length - payloadStart) {
            Log.e(TAG, "Payload exceeds data bounds: " +
                  payloadStart + " + " + payloadLength + " > " + ndefData.length);
            return;
        }

        if (isTextRecord) {
            parseTextRecord(ndefData, payloadStart, payloadLength);
        } else if (isJsonMimeRecord) {
            parseJsonMimeRecord(ndefData, payloadStart, payloadLength);
        } else if (isUriRecord) {
            parseUriRecord(ndefData, payloadStart, payloadLength);
        } else if (isCashuBinaryMimeRecord) {
            parseCashuBinaryTokenRecord(ndefData, payloadStart, payloadLength);
        }
    }

    private static boolean isJsonMimeType(String typeStr) {
        int semicolonIndex = typeStr.indexOf(';');
        String mediaType = (semicolonIndex >= 0 ? typeStr.substring(0, semicolonIndex) : typeStr).trim();
        return mediaType.equalsIgnoreCase(NdefConstants.JSON_MIME_TYPE);
    }

    /**
     * Parse a UTF-8 JSON payload carried in an NDEF MIME media record (application/json),
     * such as a NUT-18 PaymentRequestPayload.
     */
    private void parseJsonMimeRecord(byte[] ndefData, int payloadStart, int payloadLength) {
        try {
            byte[] payloadBytes = Arrays.copyOfRange(
                    ndefData,
                    payloadStart,
                    payloadStart + payloadLength
            );
            String jsonText = new String(payloadBytes, StandardCharsets.UTF_8);
            Log.i(TAG, "Extracted JSON MIME payload: " + jsonText);

            if (callback != null) {
                Log.i(TAG, "Calling onNdefMessageReceived with JSON MIME payload");
                callback.onNdefMessageReceived(jsonText);
            } else {
                Log.e(TAG, "Callback is null, can't deliver JSON MIME payload");
            }
        } catch (Exception e) {
            Log.e(TAG, "Error parsing JSON MIME record: " + e.getMessage(), e);
        }
    }

    /**
     * Parse a binary-encoded Cashu token carried in an NDEF MIME record.
     *
     * The record is expected to have TNF_MIME_MEDIA and type
     * {@link NdefConstants#CASHU_BINARY_MIME_TYPE}. The payload consists of
     * raw bytes that can be decoded via {@link Token#from_raw_bytes(byte[])}.
     * The resulting token is re-encoded to its canonical string form and
     * forwarded to the {@link NdefProcessor.NdefMessageCallback} as if it
     * had been received as a textual Cashu token.
     */
    private void parseCashuBinaryTokenRecord(byte[] ndefData, int payloadStart, int payloadLength) {
        try {
            byte[] payloadBytes = Arrays.copyOfRange(
                    ndefData,
                    payloadStart,
                    payloadStart + payloadLength
            );

            Log.i(TAG, "Cashu binary payload length: " + payloadBytes.length);
            Log.i(TAG, "Cashu binary payload (hex): " +
                    NdefUtils.bytesToHex(Arrays.copyOf(payloadBytes, Math.min(payloadBytes.length, 64))));

            // Parse raw bytes into a CDK Token instance via the Kotlin companion
            Token cdkToken = Token.Companion.fromRawBytes(payloadBytes);

            // Encode to canonical string representation (e.g., crawB...)
            String encodedToken = cdkToken.encode();

            Log.i(TAG, "Decoded Cashu token from binary MIME payload: " + encodedToken);

            if (callback != null) {
                Log.i(TAG, "Calling onNdefMessageReceived with Cashu token from binary payload");
                callback.onNdefMessageReceived(encodedToken);
            } else {
                Log.e(TAG, "Callback is null, can't deliver binary Cashu token");
            }
        } catch (Exception e) {
            Log.e(TAG, "Error parsing Cashu binary MIME record: " + e.getMessage(), e);
        }
    }
    
    /**
     * Parse a text record
     */
    private void parseTextRecord(byte[] ndefData, int payloadStart, int payloadLength) {
        try {
            // For a Text record, first payload byte is the status byte
            byte status = ndefData[payloadStart];
            // Lower 6 bits of status indicate the language code length
            int languageCodeLength = status & NdefConstants.LANGUAGE_CODE_MASK;
            Log.i(TAG, "Language code length: " + languageCodeLength);
            
            int textStart = payloadStart + 1 + languageCodeLength;
            int textLength = payloadLength - 1 - languageCodeLength;
            Log.i(TAG, "Text start position: " + textStart + ", length: " + textLength);
            
            if (textLength < 0 || textStart + textLength > ndefData.length) {
                Log.e(TAG, "Text extraction bounds invalid or exceed data size: " +
                      textStart + " + " + textLength + " > " + ndefData.length);
                return;
            }
            
            Charset charset = (status & 0x80) != 0 ? StandardCharsets.UTF_16 : StandardCharsets.UTF_8;
            byte[] textBytes = Arrays.copyOfRange(ndefData, textStart, textStart + textLength);
            String text = new String(textBytes, charset);
            
            Log.i(TAG, "Extracted text: " + text);
            
            // Call the callback if set
            if (callback != null) {
                Log.i(TAG, "Calling onNdefMessageReceived with text: " + text);
                callback.onNdefMessageReceived(text);
            } else {
                Log.e(TAG, "Callback is null, can't deliver message");
            }
        } catch (Exception e) {
            Log.e(TAG, "Error parsing text record: " + e.getMessage(), e);
        }
    }
    
    /**
     * Parse a URI record
     */
    private void parseUriRecord(byte[] ndefData, int payloadStart, int payloadLength) {
        try {
            // URI Record handling - first byte is the URI identifier code
            byte uriIdentifierCode = ndefData[payloadStart];
            Log.i(TAG, "URI identifier code: " + uriIdentifierCode);
            
            int uriStart = payloadStart + 1;
            int uriLength = payloadLength - 1;
            Log.i(TAG, "URI start position: " + uriStart + ", length: " + uriLength);
            
            if (uriStart + uriLength > ndefData.length) {
                Log.e(TAG, "URI extraction bounds exceed data size");
                return;
            }
            
            byte[] uriBytes = Arrays.copyOfRange(ndefData, uriStart, uriStart + uriLength);
            String uri = new String(uriBytes, "UTF-8");
            
            // Prepend the URI prefix according to the identifier code
            String prefix = NdefUriProcessor.getUriPrefix(uriIdentifierCode);
            String fullUri = prefix + uri;
            Log.i(TAG, "Extracted URI: " + fullUri);
            
            // Call the callback if set
            if (callback != null) {
                Log.i(TAG, "Calling onNdefMessageReceived with URI: " + fullUri);
                callback.onNdefMessageReceived(fullUri);
            } else {
                Log.e(TAG, "Callback is null, can't deliver message");
            }
        } catch (Exception e) {
            Log.e(TAG, "Error parsing URI record: " + e.getMessage(), e);
        }
    }
}

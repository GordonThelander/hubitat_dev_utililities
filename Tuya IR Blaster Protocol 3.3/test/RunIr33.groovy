/**
 *  Checks the driver's protocol-3.3 framing against a frame tinytuya really built.
 *  Takes the protocol and helper sections straight out of the driver so the test
 *  exercises the shipped code, not a copy of it.
 */
import groovy.json.JsonSlurper

String source = new File('TuyaIrBlaster.groovy').text
int start = source.indexOf('// ===================== protocol 3.3')
String sandbox = '''
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
''' + source.substring(start)

Script proto = new GroovyShell().parse(sandbox)

Map ref = (Map) new JsonSlurper().parse(new File('ref33.json'))
byte[] key = ((String) ref.key).getBytes('ISO-8859-1')
byte[] json = ((String) ref.json).getBytes('UTF-8')

byte[] mine = (byte[]) proto.invokeMethod('packFrame33',
        [key, (long) ref.seqno, (int) ref.cmd, json] as Object[])
String mineHex = (String) proto.invokeMethod('toHex', [mine] as Object[])

if (mineHex == ref.frame) {
    println "PASS  frame matches tinytuya byte for byte (${mine.length} bytes)"
} else {
    println "FAIL  frames differ"
    println "  tinytuya: ${ref.frame}"
    println "  driver  : ${mineHex}"
    int at = 0
    while (at < Math.min(mineHex.length(), ((String) ref.frame).length())
           && mineHex[at] == ((String) ref.frame)[at]) { at++ }
    println "  first difference at hex character ${at} (byte ${(int) (at / 2)})"
    System.exit(1)
}

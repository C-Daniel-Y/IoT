#include <Arduino.h>
#include <WiFi.h>
#include <WebServer.h>
#include <Preferences.h>
#include <mbedtls/md.h>
#include <mbedtls/pkcs5.h>
#include <sys/time.h>
#include "claves_locales.h"
#include "Auditoria.h"

// Bloque de configuración del ESP32
constexpr byte PIN_RX_UNO = 16;
constexpr byte PIN_TX_UNO = 17;
constexpr unsigned long INTERVALO_REVISION_MS = 1000;
constexpr unsigned long ESPERA_UNO_MS = 300;
Preferences preferences;
AuditoriaCaja auditoria;
WebServer server(80);

const byte PIN_DIGITS = 6;
const byte PIN_SALT_BYTES = 16;
const byte PIN_HASH_BYTES = 32;
const uint32_t PIN_HASH_ITERATIONS = 20000;
const byte MAX_BAD_PINS = 3;
const uint32_t NONCE_LIFETIME_MS = 15000;
const byte NONCE_SLOTS = 8;

// Bloque de estado y autenticación
struct SafeSnapshot {
  bool locked;
  bool hasPin;
  byte pinSalt[PIN_SALT_BYTES];
  byte pinHash[PIN_HASH_BYTES];
  uint32_t version;
  byte badPinCount;
};

SafeSnapshot safeState = {};

struct ChallengeSlot {
  char value[33];
  uint32_t createdAt;
  bool used;
};

ChallengeSlot challenges[NONCE_SLOTS] = {};
byte nextChallengeSlot = 0;
enum LocalMode : byte {
  MODE_READY,
  MODE_ENTER_NEW_PIN,
  MODE_CONFIRM_NEW_PIN,
  MODE_ENTER_UNLOCK_PIN,
  MODE_VERIFY_CARD_PIN,
  MODE_ENROLL_CARD
};

LocalMode localMode = MODE_READY;
String typedDigits;
String firstNewPin;
bool unoDisponible = false;
unsigned long ultimaRevision = 0;
uint32_t numeroOrden = 0;
char pantalla[33];
char lineaUno[24];
byte longitudUno = 0;
bool descartarLineaUno = false;
String teclasPendientes;
String usuarioParaTarjeta;
uint32_t asignacionHasta = 0;
uint32_t revisionTarjetas = 0;
char tarjetaPendiente[21];
unsigned long registroTarjetaHasta = 0;
unsigned long avisoHasta = 0;
unsigned long lecturaVisibleHasta = 0;

// Bloque de codificación y comparación
int hexValue(char c) {
  if (c >= '0' && c <= '9') return c - '0';
  if (c >= 'a' && c <= 'f') return c - 'a' + 10;
  if (c >= 'A' && c <= 'F') return c - 'A' + 10;
  return -1;
}

bool hexToBytes(const String &hex, byte *output, size_t outputLength) {
  if (hex.length() != outputLength * 2) return false;

  for (size_t i = 0; i < outputLength; i++) {
    int high = hexValue(hex[i * 2]);
    int low = hexValue(hex[i * 2 + 1]);
    if (high < 0 || low < 0) return false;
    output[i] = (byte)((high << 4) | low);
  }
  return true;
}

String bytesToHex(const byte *bytes, size_t length) {
  const char digits[] = "0123456789abcdef";
  String result;
  result.reserve(length * 2);

  for (size_t i = 0; i < length; i++) {
    result += digits[bytes[i] >> 4];
    result += digits[bytes[i] & 0x0F];
  }
  return result;
}

bool constantTimeHexEquals(const String &left, const String &right) {
  if (left.length() != right.length()) return false;

  byte difference = 0;
  for (size_t i = 0; i < left.length(); i++) {
    difference |= (byte)(left[i] ^ right[i]);
  }
  return difference == 0;
}

SafeSnapshot getSafeSnapshot() {
  return safeState;
}

bool isLockedOut(const SafeSnapshot &state) {
  return state.badPinCount >= MAX_BAD_PINS;
}

bool clearBadPins() {
  if (!safeState.badPinCount) return true;
  if (preferences.putUChar("badPins", 0) != 1) return false;
  safeState.badPinCount = 0;
  safeState.version++;
  return true;
}

// Bloque de validación de PIN

bool derivePinHash(const String &pin, const byte *salt, byte *result) {
  return mbedtls_pkcs5_pbkdf2_hmac_ext(
    MBEDTLS_MD_SHA256,
    (const unsigned char *)pin.c_str(), pin.length(),
    salt, PIN_SALT_BYTES,
    PIN_HASH_ITERATIONS,
    PIN_HASH_BYTES,
    result
  ) == 0;
}

bool verifyPinText(const String &pin) {
  SafeSnapshot state = getSafeSnapshot();
  if (!state.hasPin || pin.length() != PIN_DIGITS || isLockedOut(state)) return false;

  byte candidate[PIN_HASH_BYTES];
  if (!derivePinHash(pin, state.pinSalt, candidate)) return false;

  byte difference = 0;
  for (byte i = 0; i < PIN_HASH_BYTES; i++) {
    difference |= candidate[i] ^ state.pinHash[i];
  }
  memset(candidate, 0, sizeof(candidate));
  return difference == 0;
}

bool verifyPinProof(const String &proofHex, const String &nonce, const String &action) {
  SafeSnapshot state = getSafeSnapshot();
  if (!state.hasPin || isLockedOut(state)) return false;

  String message = nonce + "\n" + action;
  byte expected[PIN_HASH_BYTES];
  const mbedtls_md_info_t *sha256 = mbedtls_md_info_from_type(MBEDTLS_MD_SHA256);
  if (sha256 == nullptr) return false;

  int result = mbedtls_md_hmac(
    sha256,
    state.pinHash, sizeof(state.pinHash),
    (const unsigned char *)message.c_str(), message.length(),
    expected
  );
  if (result != 0) return false;

  String expectedHex = bytesToHex(expected, sizeof(expected));
  memset(expected, 0, sizeof(expected));
  return constantTimeHexEquals(expectedHex, proofHex);
}

// Bloque del enlace serial con el Uno
bool leerLineaUno() {
  while (Serial2.available() > 0) {
    char c = static_cast<char>(Serial2.read());
    if (c == '\n') {
      byte longitud = longitudUno;
      bool completa = !descartarLineaUno;
      longitudUno = 0;
      descartarLineaUno = false;
      if (!completa) continue;
      lineaUno[longitud] = '\0';
      if (strcmp(lineaUno, "RC522 OK") == 0 || strcmp(lineaUno, "RC522 ERROR") == 0) {
        Serial.println(lineaUno);
        continue;
      }
      if (longitud == 2 && lineaUno[0] == 'K') {
        if (teclasPendientes.length() < 12) teclasPendientes += lineaUno[1];
        continue;
      }
      if (lineaUno[0] == 'C') {
        if (longitud != 9 && longitud != 15 && longitud != 21) continue;
        bool valido = true;
        for (byte i = 1; i < longitud; i++) {
          if (hexValue(lineaUno[i]) < 0) valido = false;
        }
        if (valido) {
          memcpy(tarjetaPendiente, lineaUno + 1, longitud);
          Serial.println("RFID: tarjeta leida por el Uno.");
        }
        continue;
      }
      return true;
    }
    if (c == '\r' || descartarLineaUno) continue;
    if (longitudUno < sizeof(lineaUno) - 1) lineaUno[longitudUno++] = c;
    else descartarLineaUno = true;
  }
  return false;
}

char pedirAlUno(char operacion) {
  char orden[10];
  snprintf(orden, sizeof(orden), "%c%08lX", operacion, static_cast<unsigned long>(++numeroOrden));
  Serial2.print(orden);
  Serial2.write('\n');

  unsigned long inicio = millis();
  while (millis() - inicio < ESPERA_UNO_MS) {
    if (leerLineaUno() && strlen(lineaUno) == 10 && memcmp(lineaUno, orden, 9) == 0) {
      return lineaUno[9];
    }
    delay(1);
  }
  return '\0';
}

void enviarPantalla() {
  Serial2.write('D');
  Serial2.println(pantalla);
}

void mostrar(const char *primera, const char *segunda = "") {
  lecturaVisibleHasta = 0;
  snprintf(pantalla, sizeof(pantalla), "%-16.16s%-16.16s", primera, segunda);
  if (unoDisponible) enviarPantalla();
}

bool setLockedState(bool nuevoEstado, char metodo, const char *usuario) {
  if (!nuevoEstado && isLockedOut(safeState)) return false;
  char accion = nuevoEstado ? 'L' : 'U';
  if (!unoDisponible || pedirAlUno(accion) != accion) {
    unoDisponible = false;
    return false;
  }
  if (safeState.locked != nuevoEstado) {
    if (!auditoria.guardar(nuevoEstado, metodo, usuario)) {
      pedirAlUno(safeState.locked ? 'L' : 'U');
      unoDisponible = false;
      return false;
    }
    safeState.locked = nuevoEstado;
    safeState.version++;
  }
  return true;
}

void revisarEnlace() {
  if (millis() - ultimaRevision < INTERVALO_REVISION_MS) return;
  ultimaRevision = millis();
  char esperado = safeState.locked ? 'L' : 'U';
  char actual = pedirAlUno('Q');
  bool conectado = actual == esperado || ((actual == '?' || actual == 'L' || actual == 'U') &&
                                         pedirAlUno(esperado) == esperado);
  if (conectado && (!unoDisponible || actual != esperado)) enviarPantalla();
  if (conectado != unoDisponible) Serial.println(conectado ? "Arduino Uno conectado." : "Arduino Uno sin respuesta.");
  unoDisponible = conectado;
}

// Bloque de persistencia del PIN
bool saveNewPin(const String &pin) {
  if (isLockedOut(safeState)) return false;
  byte salt[PIN_SALT_BYTES];
  byte hash[PIN_HASH_BYTES];
  for (byte i = 0; i < sizeof(salt); i += 4) {
    uint32_t randomValue = esp_random();
    memcpy(&salt[i], &randomValue, sizeof(randomValue));
  }
  if (!derivePinHash(pin, salt, hash)) return false;

  bool saved = preferences.putBytes("pinSalt", salt, sizeof(salt)) == sizeof(salt);
  saved = preferences.putBytes("pinHash", hash, sizeof(hash)) == sizeof(hash) && saved;
  if (saved) {
    memcpy(safeState.pinSalt, salt, sizeof(salt));
    memcpy(safeState.pinHash, hash, sizeof(hash));
    safeState.hasPin = true;
    safeState.version++;
  }
  memset(hash, 0, sizeof(hash));
  return saved;
}

void loadSavedState() {
  size_t saltLength = preferences.getBytesLength("pinSalt");
  size_t hashLength = preferences.getBytesLength("pinHash");
  bool hasSavedPin = saltLength == PIN_SALT_BYTES && hashLength == PIN_HASH_BYTES;

  byte savedSalt[PIN_SALT_BYTES] = {};
  byte savedHash[PIN_HASH_BYTES] = {};
  bool savedLocked = hasSavedPin ? preferences.getBool("locked", true) : false;
  if (hasSavedPin) {
    preferences.getBytes("pinSalt", savedSalt, PIN_SALT_BYTES);
    preferences.getBytes("pinHash", savedHash, PIN_HASH_BYTES);
  }

  safeState.hasPin = hasSavedPin;
  safeState.locked = savedLocked;
  safeState.version = 1;
  safeState.badPinCount = preferences.isKey("badPins") ? preferences.getUChar("badPins", MAX_BAD_PINS) : 0;
  if (safeState.badPinCount > MAX_BAD_PINS) safeState.badPinCount = MAX_BAD_PINS;
  if (hasSavedPin) {
    memcpy(safeState.pinSalt, savedSalt, sizeof(savedSalt));
    memcpy(safeState.pinHash, savedHash, sizeof(savedHash));
  }
  memset(savedHash, 0, sizeof(savedHash));
}

// Bloque de firma de órdenes y desafíos

bool calculateHmac(const String &message, byte *output, const char *key) {
  byte keyBytes[32];
  if (!hexToBytes(String(key), keyBytes, sizeof(keyBytes))) return false;

  const mbedtls_md_info_t *sha256 = mbedtls_md_info_from_type(MBEDTLS_MD_SHA256);
  if (sha256 == nullptr) return false;

  int result = mbedtls_md_hmac(
    sha256,
    keyBytes, sizeof(keyBytes),
    (const unsigned char *)message.c_str(), message.length(),
    output
  );

  memset(keyBytes, 0, sizeof(keyBytes));
  return result == 0;
}

String calculateHmacHex(const String &message, const char *key) {
  byte digest[32];
  if (!calculateHmac(message, digest, key)) return "";
  String result = bytesToHex(digest, sizeof(digest));
  memset(digest, 0, sizeof(digest));
  return result;
}

bool consumeChallenge(const String &nonce) {
  if (nonce.length() != 32) return false;

  bool found = false;
  for (byte i = 0; i < NONCE_SLOTS; i++) {
    if (strcmp(challenges[i].value, nonce.c_str()) == 0 && !challenges[i].used) {
      uint32_t age = millis() - challenges[i].createdAt;
      if (age <= NONCE_LIFETIME_MS) {
        challenges[i].used = true;
        found = true;
      }
      break;
    }
  }
  return found;
}

String createChallenge() {
  char nonce[33];
  byte randomBytes[16];

  for (byte i = 0; i < sizeof(randomBytes); i += 4) {
    uint32_t randomValue = esp_random();
    memcpy(&randomBytes[i], &randomValue, sizeof(randomValue));
  }

  String nonceText = bytesToHex(randomBytes, sizeof(randomBytes));
  nonceText.toCharArray(nonce, sizeof(nonce));

  ChallengeSlot &slot = challenges[nextChallengeSlot];
  strncpy(slot.value, nonce, sizeof(slot.value) - 1);
  slot.value[sizeof(slot.value) - 1] = '\0';
  slot.createdAt = millis();
  slot.used = false;
  nextChallengeSlot = (nextChallengeSlot + 1) % NONCE_SLOTS;

  return nonceText;
}

// Bloque de estado para Android

String makeStatusJson() {
  SafeSnapshot state = getSafeSnapshot();
  String salt = state.hasPin ? bytesToHex(state.pinSalt, sizeof(state.pinSalt)) : "";

  String json = "{\"locked\":";
  json += state.locked ? "true" : "false";
  json += ",\"hasPin\":";
  json += state.hasPin ? "true" : "false";
  json += ",\"clients\":" + String(WiFi.softAPgetStationNum());
  json += ",\"version\":" + String(state.version);
  json += ",\"fallosPin\":" + String(state.badPinCount);
  json += ",\"auditoria\":" + String(auditoria.ultimoNumero());
  json += ",\"tarjetas\":" + String(revisionTarjetas);
  json += ",\"pinSalt\":\"" + salt + "\"";
  json += ",\"pinIterations\":" + String(PIN_HASH_ITERATIONS);
  json += "}";
  return json;
}

void sendApiError(int status, const char *message) {
  String body = String("{\"error\":\"") + message + "\"}";
  server.send(status, "application/json", body);
}

// Bloque de validación de identidad, hora y respuestas de auditoría
bool usuarioValido(const String &uid) {
  if (uid.isEmpty() || uid.length() > LARGO_UID) return false;
  for (size_t i = 0; i < uid.length(); i++) {
    char c = uid[i];
    if (!isalnum(static_cast<unsigned char>(c)) && c != '_' && c != '-') return false;
  }
  return true;
}

bool horaValida(const String &hora) {
  if (hora.length() != 10) return false;
  for (size_t i = 0; i < hora.length(); i++) {
    if (hora[i] < '0' || hora[i] > '9') return false;
  }
  return strtoull(hora.c_str(), nullptr, 10) >= 1700000000ULL &&
         strtoull(hora.c_str(), nullptr, 10) <= UINT32_MAX;
}

void sincronizarReloj(const String &hora) {
  if (time(nullptr) >= 1700000000LL) return;
  timeval reloj = {static_cast<time_t>(strtoul(hora.c_str(), nullptr, 10)), 0};
  settimeofday(&reloj, nullptr);
}

void enviarRecibo(String contenido, const String &nonce, const char *clave) {
  String firma = calculateHmacHex(nonce + "\n" + contenido, clave);
  contenido.replace("\\", "\\\\");
  contenido.replace("\"", "\\\"");
  server.send(200, "application/json",
              String("{\"firma\":\"") + firma + "\",\"datos\":\"" + contenido + "\"}");
}

// Bloque de protección de la caja
void cancelarEntrada() {
  localMode = MODE_READY;
  typedDigits = "";
  firstNewPin = "";
  teclasPendientes = "";
  usuarioParaTarjeta = "";
  tarjetaPendiente[0] = '\0';
  avisoHasta = 0;
}

bool recordBadPin() {
  if (isLockedOut(safeState)) return true;
  safeState.badPinCount++;
  safeState.version++;
  if (preferences.putUChar("badPins", safeState.badPinCount) != 1) {
    Serial.println("PIN: error de memoria, acceso suspendido.");
    safeState.badPinCount = MAX_BAD_PINS;
  }
  if (isLockedOut(safeState)) {
    cancelarEntrada();
    if (!auditoria.guardar(safeState.locked, 'P', "")) Serial.println("PIN: error al guardar el bloqueo.");
    showHomeScreen();
    return true;
  }
  localMode = MODE_READY;
  typedDigits = "";
  firstNewPin = "";
  avisoHasta = millis() + 1100;
  mostrar("PIN incorrecto", safeState.badPinCount == 1 ? "Quedan 2" : "Queda 1 intento");
  return false;
}

// Bloque de consulta y administración firmada
void atenderAuditoria() {
  String accion = server.arg("action");
  String uid = server.arg("uid");
  String hora = server.arg("time");
  String nonce = server.arg("nonce");
  if ((accion != "LIST" && accion != "ASSIGN" && accion != "REMOVE" && accion != "RESET_PIN_ATTEMPTS") ||
      (accion == "LIST" ? !uid.isEmpty() : !usuarioValido(uid)) || !horaValida(hora)) {
    sendApiError(400, "Datos de auditoria invalidos.");
    return;
  }
  if (!consumeChallenge(nonce)) {
    sendApiError(401, "Desafio vencido o ya utilizado.");
    return;
  }
  const char *clave = DEVICE_ADMIN_API_KEY_HEX;
  String firma = calculateHmacHex(nonce + "\n" + accion + "\n" + uid + "\n" + hora, clave);
  if (firma.isEmpty() || !constantTimeHexEquals(firma, server.arg("signature"))) {
    sendApiError(401, "Clave de administracion incorrecta.");
    return;
  }
  sincronizarReloj(hora);
  if (accion == "RESET_PIN_ATTEMPTS") {
    if (!isLockedOut(safeState)) {
      sendApiError(409, "La caja no tiene un bloqueo por intentos.");
      return;
    }
    if (!clearBadPins()) {
      sendApiError(503, "Error de memoria. La caja sigue bloqueada.");
      return;
    }
    cancelarEntrada();
    showHomeScreen();
  } else if (accion == "ASSIGN") {
    if (isLockedOut(safeState) || !unoDisponible || safeState.locked || !safeState.hasPin || localMode != MODE_READY) {
      sendApiError(409, "Abre la caja y vuelve al menu del teclado antes de asignar la tarjeta.");
      return;
    }
    usuarioParaTarjeta = uid;
    asignacionHasta = millis() + 90000;
  } else if (accion == "REMOVE") {
    for (auto &tarjeta : auditoria.tarjetas) {
      if (uid != tarjeta.usuario) continue;
      TarjetaCaja anterior = tarjeta;
      tarjeta = {};
      if (!auditoria.guardarTarjetas()) {
        tarjeta = anterior;
        sendApiError(503, "No se pudo guardar el cambio.");
        return;
      }
      revisionTarjetas++;
      break;
    }
    if (uid == usuarioParaTarjeta) usuarioParaTarjeta = "";
  }
  if (accion != "LIST") {
    enviarRecibo("{\"ok\":true}", nonce, clave);
    return;
  }
  String datos = String("{\"numero\":") + auditoria.ultimoNumero() + ",\"revision\":" + revisionTarjetas;
  datos += ",\"bloqueosPin\":" + auditoria.jsonEventos(true);
  datos += ",\"eventos\":" + auditoria.jsonEventos(false) + ",\"tarjetas\":[";
  bool primera = true;
  for (const auto &tarjeta : auditoria.tarjetas) {
    if (tarjeta.usuario[0] == '\0') continue;
    if (!primera) datos += ',';
    datos += String("\"") + tarjeta.usuario + "\"";
    primera = false;
  }
  enviarRecibo(datos + "]}", nonce, clave);
}

// Bloque de órdenes autenticadas desde Android
void atenderOrden() {
  if (!unoDisponible) {
    sendApiError(503, "El Arduino Uno no responde por serial.");
    return;
  }
  if (!server.hasArg("action") || !server.hasArg("nonce") || !server.hasArg("signature")) {
    sendApiError(400, "Faltan datos de la orden.");
    return;
  }

  String action = server.arg("action");
  String nonce = server.arg("nonce");
  String signature = server.arg("signature");
  String pinProof = server.arg("pinProof");
  String uid = server.arg("uid");
  String hora = server.arg("time");
  bool conIdentidad = server.hasArg("uid") || server.hasArg("time");
  bool bloquear = action == "LOCK";

  if (!bloquear && action != "UNLOCK") {
    sendApiError(400, "Acción no reconocida.");
    return;
  }
  if (conIdentidad && (!usuarioValido(uid) || !horaValida(hora))) {
    sendApiError(400, "Identidad u hora invalida.");
    return;
  }
  if (!consumeChallenge(nonce)) {
    sendApiError(401, "Desafío vencido o ya utilizado.");
    return;
  }

  String firmado = nonce + "\n" + action + "\n" + pinProof;
  if (conIdentidad) firmado += "\n" + uid + "\n" + hora;
  String expectedSignature = calculateHmacHex(firmado, DEVICE_API_KEY_HEX);
  if (expectedSignature.isEmpty() || !constantTimeHexEquals(expectedSignature, signature)) {
    sendApiError(401, "Firma de dispositivo incorrecta.");
    return;
  }
  if (!safeState.hasPin) {
    sendApiError(409, "Configura primero un PIN desde el teclado.");
    return;
  }
  if (conIdentidad) sincronizarReloj(hora);
  if (!bloquear) {
    if (isLockedOut(safeState)) {
      sendApiError(423, "Acceso bloqueado. Contacta al administrador.");
      return;
    }
    if (!verifyPinProof(pinProof, nonce, action)) {
      if (recordBadPin()) sendApiError(423, "Acceso bloqueado. Contacta al administrador.");
      else sendApiError(401, "PIN incorrecto.");
      return;
    }
    if (!clearBadPins()) {
      sendApiError(503, "Error de memoria. No se pudo restablecer el contador.");
      return;
    }
  }

  uint32_t anterior = auditoria.ultimoNumero();
  if (!setLockedState(bloquear, 'A', uid.c_str())) {
    sendApiError(503, "No se pudo confirmar y guardar la orden. Revisa la caja.");
    return;
  }
  localMode = MODE_READY;
  typedDigits = "";
  firstNewPin = "";
  avisoHasta = 0;
  showHomeScreen();
  if (conIdentidad) {
    uint32_t nuevo = auditoria.ultimoNumero();
    String evento = nuevo == anterior ? "null" : auditoria.jsonEvento(nuevo);
    enviarRecibo("{\"evento\":" + evento + "}", nonce, DEVICE_API_KEY_HEX);
  } else {
    server.send(200, "application/json", "{\"accepted\":true}");
  }
}

void configureApi() {
  server.on("/api/status", HTTP_GET, []() {
    if (!unoDisponible) {
      sendApiError(503, "El Arduino Uno no responde por serial.");
      return;
    }
    server.send(200, "application/json", makeStatusJson());
  });
  server.on("/api/challenge", HTTP_GET, []() {
    String body = String("{\"nonce\":\"") + createChallenge() + "\"}";
    server.send(200, "application/json", body);
  });
  server.on("/api/command", HTTP_POST, atenderOrden);
  server.on("/api/audit", HTTP_POST, atenderAuditoria);
  server.onNotFound([]() { sendApiError(404, "Ruta no encontrada."); });
  server.begin();
}

void configureWifi() {
  WiFi.mode(WIFI_AP);
  WiFi.softAPConfig(
    IPAddress(192, 168, 4, 1),
    IPAddress(192, 168, 4, 1),
    IPAddress(255, 255, 255, 0)
  );

  bool started = WiFi.softAP(WIFI_SSID, WIFI_PASSWORD, 6, false, 4);
  if (!started) {
    Serial.println("No se pudo iniciar el punto de acceso Wi-Fi.");
  }
}

// Bloque de interfaz física y captura del PIN
void showHomeScreen() {
  if (isLockedOut(safeState)) {
    mostrar("Acceso bloqueado", safeState.locked ? "Requiere admin" : "#=Cerrar / admin");
    return;
  }
  mostrar(safeState.locked ? "Caja bloqueada" : "Caja abierta",
          safeState.locked ? "PIN o tarjeta" : "A=PIN B=RFID #");
}

void mostrarEntradaPin() {
  const char *titulo = "PIN para abrir";
  if (localMode == MODE_ENTER_NEW_PIN) titulo = "Nuevo PIN 6 dig.";
  if (localMode == MODE_CONFIRM_NEW_PIN) titulo = "Confirma PIN";
  if (localMode == MODE_VERIFY_CARD_PIN) titulo = "PIN para tarjeta";
  char campo[] = "[______] *=Borra";
  for (byte i = 0; i < typedDigits.length(); i++) campo[i + 1] = '*';
  mostrar(titulo, campo);
}

void beginPinEntry(LocalMode mode) {
  localMode = mode;
  typedDigits = "";
  mostrarEntradaPin();
}

void avisoLocal(const char *mensaje) {
  localMode = MODE_READY;
  typedDigits = "";
  firstNewPin = "";
  mostrar(mensaje);
  avisoHasta = millis() + 1100;
}

void handleLocalPinResult() {
  if (localMode == MODE_ENTER_NEW_PIN) {
    firstNewPin = typedDigits;
    beginPinEntry(MODE_CONFIRM_NEW_PIN);
    return;
  }
  if (localMode == MODE_CONFIRM_NEW_PIN) {
    if (typedDigits != firstNewPin) avisoLocal("PIN no coincide");
    else if (saveNewPin(typedDigits)) avisoLocal("PIN guardado");
    else avisoLocal("Error al guardar");
    return;
  }
  if (!verifyPinText(typedDigits)) {
    recordBadPin();
  } else if (!clearBadPins()) {
    avisoLocal("Error de memoria");
  } else if (localMode == MODE_VERIFY_CARD_PIN) {
    typedDigits = "";
    tarjetaPendiente[0] = '\0';
    localMode = MODE_ENROLL_CARD;
    registroTarjetaHasta = millis() + 15000;
    mostrar("Acerca tarjeta", "*=Cancelar");
  } else if (setLockedState(false, 'K', "")) {
    avisoLocal("Caja abierta");
  } else {
    avisoLocal("Uno sin enlace");
  }
}

void handleKeypad(char key) {
  if (isLockedOut(safeState) && (safeState.locked || key != '#')) return;
  if (localMode == MODE_ENROLL_CARD) {
    if (key == '*') {
      usuarioParaTarjeta = "";
      avisoLocal("Registro cancel.");
    }
    return;
  }
  if (key == '*') {
    if (typedDigits.length() > 0) {
      typedDigits.remove(typedDigits.length() - 1);
      mostrarEntradaPin();
    }
    return;
  }

  bool digito = key >= '0' && key <= '9';
  if (localMode == MODE_READY) {
    if (safeState.locked && digito) {
      beginPinEntry(MODE_ENTER_UNLOCK_PIN);
    } else if (!safeState.locked && key == 'A') {
      beginPinEntry(MODE_ENTER_NEW_PIN);
      return;
    } else if (!safeState.locked && key == 'B' && safeState.hasPin) {
      beginPinEntry(MODE_VERIFY_CARD_PIN);
      return;
    } else if (!safeState.locked && key == '#') {
      if (setLockedState(true, 'K', "")) showHomeScreen();
      else avisoLocal("Uno sin enlace");
      return;
    } else {
      return;
    }
  }

  if (digito) {
    typedDigits += key;
    mostrarEntradaPin();
    if (typedDigits.length() == PIN_DIGITS) handleLocalPinResult();
  }
}

// Bloque de registro y lectura de tarjeta
TarjetaCaja *buscarTarjeta(const String &huella) {
  for (auto &tarjeta : auditoria.tarjetas) {
    if (huella == tarjeta.huella) return &tarjeta;
  }
  return nullptr;
}

RegistroTarjeta registrarTarjeta(const String &huella, const String &usuario) {
  TarjetaCaja *existente = buscarTarjeta(huella);
  if (existente && usuario == existente->usuario) return RegistroTarjeta::YaRegistrada;
  if (existente && existente->usuario[0] != '\0') return RegistroTarjeta::OtraCuenta;

  TarjetaCaja *destino = nullptr;
  for (auto &tarjeta : auditoria.tarjetas) {
    if (tarjeta.huella[0] != '\0' && usuario == tarjeta.usuario) {
      destino = &tarjeta;
      break;
    }
    if (destino == nullptr && tarjeta.huella[0] == '\0') destino = &tarjeta;
  }
  if (destino == nullptr) destino = existente;
  if (destino == nullptr) return RegistroTarjeta::SinEspacio;
  TarjetaCaja anterior = *destino;
  TarjetaCaja anteriorExistente = {};
  if (existente && existente != destino) {
    anteriorExistente = *existente;
    *existente = {};
  }
  strlcpy(destino->huella, huella.c_str(), sizeof(destino->huella));
  strlcpy(destino->usuario, usuario.c_str(), sizeof(destino->usuario));
  if (!auditoria.guardarTarjetas()) {
    *destino = anterior;
    if (existente && existente != destino) *existente = anteriorExistente;
    return RegistroTarjeta::ErrorMemoria;
  }
  revisionTarjetas++;
  return RegistroTarjeta::Guardada;
}

// Bloque de resultado del registro RFID
void mostrarRegistro(RegistroTarjeta resultado, bool conCuenta) {
  switch (resultado) {
    case RegistroTarjeta::Guardada:
      avisoLocal("Tarjeta guardada");
      Serial.println(conCuenta ? "RFID: vinculada a la cuenta." : "RFID: guardada localmente.");
      break;
    case RegistroTarjeta::YaRegistrada:
      avisoLocal("Ya registrada");
      Serial.println("RFID: tarjeta ya registrada. Cierra y prueba la apertura.");
      break;
    case RegistroTarjeta::OtraCuenta:
      avisoLocal(conCuenta ? "De otra cuenta" : "Ya tiene cuenta");
      Serial.println("RFID: la tarjeta ya tiene una cuenta. Revisa Gestionar tarjetas.");
      break;
    case RegistroTarjeta::SinEspacio:
      avisoLocal("Registro lleno");
      Serial.println("RFID: los espacios para tarjetas estan ocupados.");
      break;
    case RegistroTarjeta::ErrorMemoria:
      avisoLocal("Error memoria");
      Serial.println("RFID: fallo al guardar en NVS. Se conserva el registro anterior.");
      break;
  }
  avisoHasta = millis() + 3000;
}

void atenderTarjeta(const char *uid) {
  if (isLockedOut(safeState)) return;
  if (!safeState.hasPin) {
    Serial.println("RFID: configura el PIN primero.");
    return;
  }
  if (!safeState.locked && localMode != MODE_ENROLL_CARD) {
    if (localMode == MODE_READY && avisoHasta == 0) {
      mostrar("Tarjeta leida", "Abierta B=RFID");
      lecturaVisibleHasta = millis() + 1500;
    } else {
      Serial.println("RFID: retira la tarjeta y espera el mensaje Acerca tarjeta.");
    }
    return;
  }
  String huella = calculateHmacHex(String("RFID\n") + uid, DEVICE_ADMIN_API_KEY_HEX);
  if (huella.isEmpty()) {
    avisoLocal("Error de tarjeta");
    return;
  }
  if (localMode == MODE_ENROLL_CARD && !safeState.locked) {
    String usuario = usuarioParaTarjeta;
    usuarioParaTarjeta = "";
    mostrarRegistro(registrarTarjeta(huella, usuario), !usuario.isEmpty());
    return;
  }

  TarjetaCaja *tarjeta = buscarTarjeta(huella);
  if (tarjeta == nullptr) {
    avisoLocal("Tarjeta invalida");
  } else if (setLockedState(false, 'R', tarjeta->usuario)) {
    avisoLocal("Caja abierta");
  } else {
    avisoLocal("Uno sin enlace");
  }
}

// Bloque de lectura serial USB desde Android
void atenderUsb() {
  static char linea[24];
  static byte longitud = 0;
  static bool descartar = false;
  for (byte i = 0; i < 64 && Serial.available(); i++) {
    char letra = Serial.read();
    if (letra == '\r') continue;
    if (letra == '\n') {
      linea[longitud] = '\0';
      if (!descartar && strcmp(linea, "CF:NVS") == 0) {
        auditoria.diagnosticoMemoria();
      } else if (!descartar && strcmp(linea, "CF:STATUS") == 0) {
        Serial.print("CF:{\"uno\":");
        Serial.print(unoDisponible ? "true" : "false");
        Serial.print(",\"bloqueada\":");
        Serial.print(safeState.locked ? "true" : "false");
        Serial.print(",\"fallosPin\":");
        Serial.print(safeState.badPinCount);
        Serial.println("}");
      }
      longitud = 0;
      descartar = false;
    } else if (!descartar) {
      if (longitud < sizeof(linea) - 1) linea[longitud++] = letra;
      else descartar = true;
    }
  }
}

// Bloque de inicio y ciclo principal
void setup() {
  Serial.begin(115200);
  Serial2.begin(115200, SERIAL_8N1, PIN_RX_UNO, PIN_TX_UNO);
  numeroOrden = esp_random();
  teclasPendientes.reserve(12);
  preferences.begin("safe-state", false);
  loadSavedState();
  auditoria.iniciar(safeState.locked);
  if (!auditoria.tieneRegistroTarjetas() && preferences.isKey("cardUid")) {
    String anterior = preferences.getString("cardUid", "");
    String huella = calculateHmacHex(String("RFID\n") + anterior, DEVICE_ADMIN_API_KEY_HEX);
    if (!anterior.isEmpty() && !huella.isEmpty()) registrarTarjeta(huella, "");
  }
  if (auditoria.tieneRegistroTarjetas() && preferences.isKey("cardUid")) preferences.remove("cardUid");

  if (safeState.hasPin) showHomeScreen();
  else beginPinEntry(MODE_ENTER_NEW_PIN);

  configureWifi();
  configureApi();
  Serial.print("Red Wi-Fi: ");
  Serial.println(WIFI_SSID);
  Serial.print("Dirección: ");
  Serial.println(WiFi.softAPIP());
}

void loop() {
  revisarEnlace();
  atenderUsb();
  server.handleClient();
  leerLineaUno();

  if (lecturaVisibleHasta != 0 && static_cast<int32_t>(millis() - lecturaVisibleHasta) >= 0) {
    showHomeScreen();
  }
  if (!usuarioParaTarjeta.isEmpty() && static_cast<int32_t>(millis() - asignacionHasta) >= 0) {
    if (localMode == MODE_VERIFY_CARD_PIN || localMode == MODE_ENROLL_CARD) {
      avisoLocal("Plazo vencido");
    }
    usuarioParaTarjeta = "";
  }
  if (avisoHasta != 0 && static_cast<int32_t>(millis() - avisoHasta) >= 0) {
    avisoHasta = 0;
    if (safeState.hasPin) showHomeScreen();
    else beginPinEntry(MODE_ENTER_NEW_PIN);
  }

  while (teclasPendientes.length() > 0) {
    char tecla = teclasPendientes[0];
    teclasPendientes.remove(0, 1);
    if (unoDisponible && avisoHasta == 0) handleKeypad(tecla);
  }
  if (localMode == MODE_ENROLL_CARD && static_cast<int32_t>(millis() - registroTarjetaHasta) >= 0) {
    usuarioParaTarjeta = "";
    avisoLocal("Tiempo agotado");
  }
  if (tarjetaPendiente[0] != '\0') {
    char uid[sizeof(tarjetaPendiente)];
    strcpy(uid, tarjetaPendiente);
    tarjetaPendiente[0] = '\0';
    if (unoDisponible) atenderTarjeta(uid);
    else Serial.println("RFID: Uno sin enlace. Vuelve a acercar la tarjeta.");
  }
  delay(2);
}

#include <Arduino.h>
#include <Keypad.h>
#include <LiquidCrystal_I2C.h>
#include <MFRC522.h>
#include <Servo.h>
#include <SPI.h>

// Bloque de pines del Arduino Uno
constexpr byte PIN_SERVO = 10;
constexpr byte PIN_RC522_SS = A2;
constexpr byte PIN_RC522_RST = A3;
constexpr byte ANGULO_BLOQUEADO = 0;
constexpr byte ANGULO_ABIERTO = 90;
byte filas[] = {2, 3, 4, 5};
byte columnas[] = {6, 7, 8, 9};
char teclas[4][4] = {
  {'1', '4', '7', 'A'},
  {'2', '5', '8', 'B'},
  {'3', '6', '9', 'C'},
  {'*', '0', '#', 'D'}
};

Keypad teclado(makeKeymap(teclas), filas, columnas, 4, 4);
LiquidCrystal_I2C lcd(0x27, 16, 2);
MFRC522 lector(PIN_RC522_SS, PIN_RC522_RST);
Servo servo;
char estado = '?';
char mensaje[34];
char pantalla[32];
byte longitud = 0;
bool descartarMensaje = false;

// Bloque de pantalla y actuadores
void mostrarPantalla(const char *texto) {
  if (memcmp(pantalla, texto, sizeof(pantalla)) == 0) return;
  memcpy(pantalla, texto, sizeof(pantalla));
  for (byte fila = 0; fila < 2; fila++) {
    lcd.setCursor(0, fila);
    for (byte columna = 0; columna < 16; columna++) {
      lcd.write(pantalla[fila * 16 + columna]);
    }
  }
}

void aplicarCierre(char nuevoEstado) {
  if (estado == nuevoEstado) return;
  servo.write(nuevoEstado == 'L' ? ANGULO_BLOQUEADO : ANGULO_ABIERTO);
  if (!servo.attached()) servo.attach(PIN_SERVO);
  estado = nuevoEstado;
}

// Bloque de recepción de órdenes del ESP32
void procesarMensaje() {
  if (longitud == 33 && mensaje[0] == 'D') {
    mostrarPantalla(mensaje + 1);
    return;
  }
  if (longitud != 9) return;
  char operacion = mensaje[0];
  if (operacion != 'Q' && operacion != 'L' && operacion != 'U') return;
  for (byte i = 1; i < 9; i++) {
    char c = mensaje[i];
    if (!((c >= '0' && c <= '9') || (c >= 'A' && c <= 'F'))) return;
  }
  if (operacion != 'Q') aplicarCierre(operacion);
  Serial.write(mensaje, longitud);
  Serial.write(estado);
  Serial.write('\n');
}

// Bloque de diagnóstico del lector
void revisarLector() {
  static byte versionAnterior = 0;
  static byte controlAnterior = 0;
  byte version = lector.PCD_ReadRegister(MFRC522::VersionReg);
  byte control = lector.PCD_ReadRegister(MFRC522::TxControlReg);
  bool responde = version != 0 && version != 0xFF;
  bool antenaActiva = (control & 0x03) == 0x03;
  bool cambio = version != versionAnterior || control != controlAnterior;
  if (cambio || !responde || !antenaActiva) {
    Serial.print(F("RC522 V=0x"));
    Serial.print(version, HEX);
    Serial.print(F(" TX=0x"));
    Serial.println(control, HEX);
    Serial.println(responde && antenaActiva ? F("RC522 OK") : F("RC522 ERROR"));
  }
  versionAnterior = version;
  controlAnterior = control;
  if (responde && !antenaActiva) lector.PCD_AntennaOn();
}

// Bloque de teclado y lector RC522
void leerControles() {
  char tecla = teclado.getKey();
  if (tecla != NO_KEY) {
    Serial.write('K');
    Serial.write(tecla);
    Serial.write('\n');
  }

  static unsigned long ultimaLectura = 0;
  unsigned long ahora = millis();
  if (ahora - ultimaLectura < 80) return;
  ultimaLectura = ahora;
  static unsigned long ultimaRevision = 0;
  if (!lector.PICC_IsNewCardPresent()) {
    if (ahora - ultimaRevision >= 2500) {
      ultimaRevision = ahora;
      revisarLector();
    }
    return;
  }
  if (!lector.PICC_ReadCardSerial()) return;
  ultimaRevision = ahora;
  const char digitos[] = "0123456789ABCDEF";
  Serial.write('C');
  for (byte i = 0; i < lector.uid.size; i++) {
    byte valor = lector.uid.uidByte[i];
    Serial.write(digitos[valor >> 4]);
    Serial.write(digitos[valor & 0x0F]);
  }
  Serial.write('\n');
  lector.PICC_HaltA();
  lector.PCD_StopCrypto1();
}

// Bloque de inicio y ciclo principal
void setup() {
  Serial.begin(115200);
  pinMode(PIN_SERVO, OUTPUT);
  digitalWrite(PIN_SERVO, LOW);
  SPI.begin();
  lector.PCD_Init();
  delay(50);
  revisarLector();
  lcd.init();
  lcd.backlight();
  lcd.print(F("Esperando ESP32"));
  lcd.setCursor(0, 1);
  lcd.print(F("Enlace serial"));
}

void loop() {
  while (Serial.available() > 0) {
    char c = static_cast<char>(Serial.read());
    if (c == '\n') {
      if (!descartarMensaje) procesarMensaje();
      longitud = 0;
      descartarMensaje = false;
    } else if (c != '\r' && !descartarMensaje) {
      if (longitud < sizeof(mensaje)) mensaje[longitud++] = c;
      else descartarMensaje = true;
    }
  }
  leerControles();
}

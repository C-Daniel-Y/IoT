#pragma once

#include <Arduino.h>
#include <Preferences.h>
#include <nvs.h>
#include <time.h>

// Bloque de almacenamiento persistente de la caja
constexpr byte CAPACIDAD_EVENTOS = 32;
constexpr byte CAPACIDAD_TARJETAS = 8;
constexpr size_t LARGO_UID = 128;

struct EventoCaja {
  uint32_t numero;
  uint32_t fecha;
  bool bloqueada;
  char metodo;
  char usuario[LARGO_UID + 1];
};

struct TarjetaCaja {
  char huella[65];
  char usuario[LARGO_UID + 1];
};

enum class RegistroTarjeta {
  Guardada,
  YaRegistrada,
  OtraCuenta,
  SinEspacio,
  ErrorMemoria
};

class AuditoriaCaja {
  Preferences memoria;
  EventoCaja eventos[CAPACIDAD_EVENTOS] = {};
  uint32_t ultimo = 0;
  uint32_t generacion = 0;
  bool registroLegible = false;
  static constexpr byte FORMATO_TARJETAS = 1;
  static constexpr size_t LARGO_HUELLA = 64;
  byte datosTarjetas[sizeof(TarjetaCaja) * CAPACIDAD_TARJETAS];

  // Bloque de lectura de tarjetas anteriores y compactas
  bool leerTarjetas() {
    if (!memoria.isKey("tarjetas")) return true;
    size_t largo = memoria.getBytesLength("tarjetas");
    if (!largo || largo > sizeof(datosTarjetas)) return false;
    if (memoria.getBytes("tarjetas", datosTarjetas, largo) != largo) return false;
    if (largo == sizeof(tarjetas)) {
      memcpy(tarjetas, datosTarjetas, largo);
      for (const auto &tarjeta : tarjetas) {
        if (tarjeta.huella[LARGO_HUELLA] || tarjeta.usuario[LARGO_UID]) return false;
      }
      return true;
    }
    if (datosTarjetas[0] != FORMATO_TARJETAS) return false;
    size_t pos = 1;
    for (auto &tarjeta : tarjetas) {
      if (pos == largo) return true;
      size_t longitudUid = datosTarjetas[pos++];
      if (longitudUid > LARGO_UID || pos + LARGO_HUELLA + longitudUid > largo) return false;
      memcpy(tarjeta.huella, datosTarjetas + pos, LARGO_HUELLA);
      pos += LARGO_HUELLA;
      memcpy(tarjeta.usuario, datosTarjetas + pos, longitudUid);
      pos += longitudUid;
    }
    return pos == largo;
  }

  void claveEvento(byte posicion, char *clave) {
    snprintf(clave, 5, "e%02u", posicion);
  }

public:
  TarjetaCaja tarjetas[CAPACIDAD_TARJETAS] = {};

  void iniciar(bool &bloqueada) {
    if (!memoria.begin("auditoria", false)) return;
    generacion = memoria.getUInt("generacion", 0);
    if (generacion == 0) {
      generacion = esp_random() | 1U;
      if (memoria.putUInt("generacion", generacion) != sizeof(generacion)) generacion = 0;
    }
    registroLegible = leerTarjetas();
    if (!registroLegible) {
      memset(tarjetas, 0, sizeof(tarjetas));
      Serial.println("RFID: registro ilegible. Escritura suspendida.");
    }
    for (byte i = 0; i < CAPACIDAD_EVENTOS; i++) {
      char clave[5];
      claveEvento(i, clave);
      EventoCaja &evento = eventos[i];
      size_t largo = memoria.getBytesLength(clave);
      if (largo <= offsetof(EventoCaja, usuario) || largo > sizeof(evento)) continue;
      EventoCaja leido = {};
      if (memoria.getBytes(clave, &leido, largo) != largo || leido.usuario[LARGO_UID]) continue;
      evento = leido;
      if (evento.numero > ultimo) {
        ultimo = evento.numero;
        bloqueada = evento.bloqueada;
      }
    }
  }

  uint32_t ultimoNumero() const { return ultimo; }

  bool guardar(bool bloqueada, char metodo, const char *usuario) {
    if (generacion == 0 || ultimo == UINT32_MAX) return false;
    EventoCaja evento = {};
    evento.numero = ultimo + 1;
    const time_t ahora = time(nullptr);
    evento.fecha = ahora >= 1700000000LL && ahora <= UINT32_MAX ? ahora : 0;
    evento.bloqueada = bloqueada;
    evento.metodo = metodo;
    strlcpy(evento.usuario, usuario, sizeof(evento.usuario));
    const byte posicion = (evento.numero - 1) % CAPACIDAD_EVENTOS;
    char clave[5];
    claveEvento(posicion, clave);
    size_t largo = offsetof(EventoCaja, usuario) + strlen(evento.usuario) + 1;
    if (memoria.putBytes(clave, &evento, largo) != largo) return false;
    eventos[posicion] = evento;
    ultimo = evento.numero;
    return true;
  }

  String jsonEvento(uint32_t numero) const {
    if (numero == 0) return "null";
    const EventoCaja &evento = eventos[(numero - 1) % CAPACIDAD_EVENTOS];
    if (evento.numero != numero) return "null";
    char id[33];
    snprintf(id, sizeof(id), "%012llx-%08lx-%08lx",
             static_cast<unsigned long long>(ESP.getEfuseMac()),
             static_cast<unsigned long>(generacion),
             static_cast<unsigned long>(numero));
    String json = String("{\"id\":\"") + id + "\",\"numero\":" + String(numero);
    json += ",\"fecha\":" + String(evento.fecha) + ",\"bloqueada\":";
    json += evento.bloqueada ? "true" : "false";
    json += String(",\"metodo\":\"") + evento.metodo + "\",\"uid\":\"" + evento.usuario + "\"}";
    return json;
  }

  String jsonEventos(bool soloBloqueos = false) const {
    String json = "[";
    uint32_t cantidad = min(ultimo, static_cast<uint32_t>(CAPACIDAD_EVENTOS));
    for (uint32_t i = cantidad; i > 0; i--) {
      uint32_t numero = ultimo - i + 1;
      const EventoCaja &evento = eventos[(numero - 1) % CAPACIDAD_EVENTOS];
      if (evento.numero != numero || (evento.metodo == 'P') != soloBloqueos) continue;
      if (json.length() > 1) json += ',';
      json += soloBloqueos ? String(evento.fecha) : jsonEvento(numero);
    }
    return json + "]";
  }

  // Bloque de almacenamiento de las tarjetas ocupadas
  bool guardarTarjetas() {
    if (!registroLegible) return false;
    size_t pos = 0;
    datosTarjetas[pos++] = FORMATO_TARJETAS;
    for (const auto &tarjeta : tarjetas) {
      if (!tarjeta.huella[0]) continue;
      size_t longitudUid = strlen(tarjeta.usuario);
      if (strlen(tarjeta.huella) != LARGO_HUELLA || longitudUid > LARGO_UID) return false;
      datosTarjetas[pos++] = static_cast<byte>(longitudUid);
      memcpy(datosTarjetas + pos, tarjeta.huella, LARGO_HUELLA);
      pos += LARGO_HUELLA;
      memcpy(datosTarjetas + pos, tarjeta.usuario, longitudUid);
      pos += longitudUid;
    }
    bool guardado = memoria.putBytes("tarjetas", datosTarjetas, pos) == pos;
    if (!guardado) diagnosticoMemoria();
    return guardado;
  }

  bool tieneRegistroTarjetas() {
    return registroLegible && memoria.isKey("tarjetas");
  }

  // Bloque de diagnóstico de almacenamiento sin datos personales
  void diagnosticoMemoria() {
    nvs_stats_t estado = {};
    esp_err_t error = nvs_get_stats(nullptr, &estado);
    if (error != ESP_OK) {
      Serial.printf("NVS: %s\n", esp_err_to_name(error));
      return;
    }
    Serial.printf("NVS: disponibles=%u tarjetasBytes=%u legible=%d\n",
                  unsigned(estado.available_entries), unsigned(memoria.getBytesLength("tarjetas")),
                  registroLegible);
  }
};

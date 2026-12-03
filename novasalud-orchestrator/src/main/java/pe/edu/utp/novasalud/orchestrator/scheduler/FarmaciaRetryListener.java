package pe.edu.utp.novasalud.orchestrator.scheduler;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import jakarta.servlet.ServletContextEvent;
import jakarta.servlet.ServletContextListener;
import jakarta.servlet.annotation.WebListener;
import pe.edu.utp.novasalud.orchestrator.audit.TraceService;
import pe.edu.utp.novasalud.orchestrator.client.AtencionApiClient;
import pe.edu.utp.novasalud.orchestrator.client.FarmaciaApiClient;
import pe.edu.utp.novasalud.orchestrator.dto.MedicamentoItemDto;
import pe.edu.utp.novasalud.orchestrator.dto.PrescripcionDto;
import pe.edu.utp.novasalud.orchestrator.util.AppLogger;
import pe.edu.utp.novasalud.orchestrator.util.JwtUtil;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Tarea programada en el Orquestador para reintentar prescripciones con estado
 * PENDIENTE_ENVIO_FARMACIA ante caídas temporales de la API de Farmacia (Resiliencia SOA Sección 12.4).
 */
@WebListener
public class FarmaciaRetryListener implements ServletContextListener {

    private ScheduledExecutorService scheduler;
    private final AtencionApiClient atencionApiClient = new AtencionApiClient();
    private final FarmaciaApiClient farmaciaApiClient = new FarmaciaApiClient();

    @Override
    public void contextInitialized(ServletContextEvent sce) {
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "novasalud-farmacia-retry-worker");
            t.setDaemon(true);
            return t;
        });

        // Ejecutar cada 2 minutos con delay inicial de 30 segundos
        scheduler.scheduleWithFixedDelay(this::reintentarPrescripcionesPendientes, 30, 120, TimeUnit.SECONDS);
        AppLogger.info(FarmaciaRetryListener.class, "Planificador de Resiliencia SOA inicializado: reintento de prescripciones cada 2 minutos.");
    }

    @Override
    public void contextDestroyed(ServletContextEvent sce) {
        if (scheduler != null && !scheduler.isShutdown()) {
            scheduler.shutdownNow();
            AppLogger.info(FarmaciaRetryListener.class, "Planificador de Resiliencia SOA detenido correctamente.");
        }
    }

    private void reintentarPrescripcionesPendientes() {
        try {
            String token = JwtUtil.generarTokenSistema();
            String correlationId = TraceService.generateCorrelationId();

            JsonArray pendientes = atencionApiClient.obtenerPendientesEnvioFarmacia(token, correlationId);
            if (pendientes == null || pendientes.isEmpty()) {
                return;
            }

            AppLogger.info(FarmaciaRetryListener.class, "Iniciando reintento de resiliencia para " + pendientes.size() + " atenciones pendientes.");

            for (JsonElement elem : pendientes) {
                if (!elem.isJsonObject()) continue;
                JsonObject atencion = elem.getAsJsonObject();

                int idAtencion = atencion.has("idAtencion") ? atencion.get("idAtencion").getAsInt() : 0;
                int idPaciente = atencion.has("idPaciente") ? atencion.get("idPaciente").getAsInt() : 0;
                int idMedico = atencion.has("idMedico") ? atencion.get("idMedico").getAsInt() : 0;
                String recetaMedica = atencion.has("recetaMedica") && !atencion.get("recetaMedica").isJsonNull() ? atencion.get("recetaMedica").getAsString() : "";
                String indicaciones = atencion.has("indicaciones") && !atencion.get("indicaciones").isJsonNull() ? atencion.get("indicaciones").getAsString() : "";

                if (idAtencion <= 0 || recetaMedica.isBlank()) {
                    continue;
                }

                PrescripcionDto prescripcion = new PrescripcionDto();
                List<MedicamentoItemDto> items = parsearMedicamentosDeReceta(recetaMedica, indicaciones);
                if (items.isEmpty()) {
                    continue;
                }
                prescripcion.setMedicamentos(items);

                JsonObject farmaciaResp = farmaciaApiClient.enviarPrescripcionAFarmacia(idPaciente, idMedico, idAtencion, indicaciones, prescripcion, token, correlationId);
                if (farmaciaResp != null) {
                    atencionApiClient.actualizarEstadoFarmacia(idAtencion, "ENVIADO_A_FARMACIA", token, correlationId);
                    TraceService.logStep(correlationId, "REINTENTO_FARMACIA_EXITOSO", "NOVASALUD-ORCHESTRATOR", "SUCCESS",
                            "Prescripción pendiente para atención ID " + idAtencion + " transferida a Farmacia con éxito (" + items.size() + " medicamento(s)).");
                    AppLogger.info(FarmaciaRetryListener.class, "Atención ID " + idAtencion + " reintentada y actualizada a ENVIADO_A_FARMACIA (" + items.size() + " medicamento(s)).");
                }
            }
        } catch (Exception ex) {
            AppLogger.error(FarmaciaRetryListener.class, "Error en ciclo de reintento de resiliencia SOA: " + ex.getMessage(), ex);
        }
    }

    /**
     * Reconstruye la lista de medicamentos individuales a partir del texto estructurado
     * persistido en atencion_medica.receta_medica:
     * "Nombre (dosis, frecuencia, duracion, Cant: N); Nombre2 (...) | notas"
     */
    private static final Pattern PATRON_MEDICAMENTO = Pattern.compile(
            "^(.*?)\\s*\\(([^()]+,\\s*[^()]+,\\s*[^()]+,\\s*Cant:\\s*(\\d+))\\)\\s*$",
            Pattern.CASE_INSENSITIVE
    );

    private List<MedicamentoItemDto> parsearMedicamentosDeReceta(String recetaMedica, String indicaciones) {
        List<MedicamentoItemDto> items = new ArrayList<>();
        if (recetaMedica == null || recetaMedica.isBlank()) {
            return items;
        }

        // Separar posibles observaciones adicionales después de " | "
        String cuerpoMedicamentos = recetaMedica;
        String notaAdicional = null;
        int idxPipe = recetaMedica.indexOf(" | ");
        if (idxPipe >= 0) {
            cuerpoMedicamentos = recetaMedica.substring(0, idxPipe).trim();
            notaAdicional = recetaMedica.substring(idxPipe + 3).trim();
        }

        String indicacionFinal = (indicaciones != null && !indicaciones.isBlank())
                ? indicaciones.trim()
                : notaAdicional;

        String[] segmentos = cuerpoMedicamentos.split(";");
        for (String seg : segmentos) {
            String texto = seg.trim();
            if (texto.isBlank()) {
                continue;
            }

            MedicamentoItemDto med = new MedicamentoItemDto();
            Matcher matcher = PATRON_MEDICAMENTO.matcher(texto);
            if (matcher.matches()) {
                String nombre = matcher.group(1).trim();
                String bloqueDetalle = matcher.group(2).trim();
                int cantidad = 1;
                try {
                    cantidad = Math.max(1, Integer.parseInt(matcher.group(3).trim()));
                } catch (NumberFormatException ignored) {
                }

                String[] partes = bloqueDetalle.split(",");
                String dosis = partes.length > 0 ? partes[0].trim() : "Según indicación médica";
                String frecuencia = partes.length > 1 ? partes[1].trim() : "Cada 8 horas";
                String duracion = partes.length > 2 ? partes[2].trim() : "3 días";

                med.setNombre(recortar(nombre, 150));
                med.setDosis(recortar(dosis, 100));
                med.setFrecuencia(recortar(frecuencia, 100));
                med.setDuracion(recortar(duracion, 100));
                med.setCantidad(cantidad);
                med.setIndicaciones(recortar(indicacionFinal, 500));
            } else {
                // Fallback para recetas escritas en texto libre sin formato estructurado
                med.setNombre(recortar(texto, 150));
                med.setCantidad(1);
                med.setDosis("Según indicación médica");
                med.setFrecuencia("Según tratamiento");
                med.setDuracion("Según evolución");
                med.setIndicaciones(recortar(indicacionFinal, 500));
            }
            items.add(med);
        }

        return items;
    }

    private String recortar(String valor, int maxLen) {
        if (valor == null) return null;
        String limpio = valor.trim();
        return limpio.length() <= maxLen ? limpio : limpio.substring(0, maxLen);
    }
}
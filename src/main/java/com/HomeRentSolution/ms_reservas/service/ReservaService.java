package com.HomeRentSolution.ms_reservas.service;

import com.HomeRentSolution.ms_reservas.exception.AccesoDenegadoException;
import feign.FeignException;
import com.HomeRentSolution.ms_reservas.client.*;
import com.HomeRentSolution.ms_reservas.dto.ms.*;
import com.HomeRentSolution.ms_reservas.config.AppConfig;
import com.HomeRentSolution.ms_reservas.dto.request.ReservaCrearRequest;
import com.HomeRentSolution.ms_reservas.dto.request.ReservaFiltroRequest;
import com.HomeRentSolution.ms_reservas.dto.response.ReservaResponse;
import com.HomeRentSolution.ms_reservas.dto.response.ReservaDetalleResponse;
import com.HomeRentSolution.ms_reservas.exception.EstadoReservaInvalidoException;
import com.HomeRentSolution.ms_reservas.exception.PropiedadNoDisponibleException;
import com.HomeRentSolution.ms_reservas.exception.RecursoNoEncontradoException;
import com.HomeRentSolution.ms_reservas.model.EstadoPropiedad;
import com.HomeRentSolution.ms_reservas.model.EstadoReserva;
import com.HomeRentSolution.ms_reservas.model.Reserva;
import com.HomeRentSolution.ms_reservas.repository.ReservaRepository;
import lombok.extern.slf4j.Slf4j;

import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;

@Slf4j
@Service
public class ReservaService {

    private final PropiedadesClient propiedadClient;
    private final ReservaRepository reservaRepository;
    private final PrecioClient precioClient;
    private final InquilinoClient inquilinosClient;
    private final PagosClient pagosClient;
    private final MensajeriaClient mensajeriaClient;
    private final LimpiezaClient limpiezaClient;
    private final RabbitTemplate rabbitTemplate;


    @Autowired
    public ReservaService(PropiedadesClient propiedadClient, ReservaRepository reservaRepository, PrecioClient precioClient, InquilinoClient inquilinosClient, PagosClient pagosClient, MensajeriaClient mensajeriaClient, LimpiezaClient limpiezaClient, RabbitTemplate rabbitTemplate) {
        this.propiedadClient = propiedadClient;
        this.reservaRepository = reservaRepository;
        this.precioClient = precioClient;
        this.inquilinosClient = inquilinosClient;
        this.pagosClient = pagosClient;
        this.mensajeriaClient = mensajeriaClient;
        this.limpiezaClient = limpiezaClient;
        this.rabbitTemplate = rabbitTemplate;
    }

    public Reserva buscarPorId(Long id) {
        return reservaRepository.findById(id)
                .orElseThrow(() -> new RuntimeException("Reserva no encontrada"));
    }

    public List<Reserva> buscarPorEstado(EstadoReserva estadoReserva) {
        return reservaRepository.findByEstadoReserva(estadoReserva);
    }

    public List<Reserva> buscarTodas() { return reservaRepository.findAll(); }

    // ─── INQUILINO DE LA SESIÓN (B-11) ─────────────────────────────────────────
    // idInquilino de una cuenta, buscado en MS-Inquilinos por el correo (el vínculo del punto B-12)
    public Long idInquilinoPorCorreo(String correo) {
        try {
            return inquilinosClient.obtenerInquilinoPorEmail(correo).getIdInquilino();
        } catch (FeignException.BadRequest e) {
            throw new RecursoNoEncontradoException("Tu cuenta no tiene un perfil de inquilino");
        }
    }

    // Un inquilino solo puede ver sus propias reservas
    public void validarDuenioDeReserva(Long idReserva, Long idInquilinoSesion) {
        if (idInquilinoSesion == null) {
            return;
        }
        Reserva reserva = buscarReservaOException(idReserva);
        if (!idInquilinoSesion.equals(reserva.getIdInquilino())) {
            throw new AccesoDenegadoException("Solo puedes ver tus propias reservas");
        }
    }

    public List<Reserva> buscarPorInquilino(Long idInquilino) {
        return reservaRepository.findByIdInquilino(idInquilino);
    }

    // ─── MAPPER PRIVADO (evita duplicación) ───────────────────────────────────

    private ReservaResponse toResponse(Reserva reserva) {
        ReservaResponse r = new ReservaResponse();
        r.setIdReserva(reserva.getIdReserva());
        r.setIdPropiedad(reserva.getIdPropiedad());
        r.setIdInquilino(reserva.getIdInquilino());
        r.setEstado(reserva.getEstadoReserva());
        r.setFechaReserva(reserva.getFechaReserva());
        r.setFechaInicio(reserva.getFechaInicio());
        r.setFechaFin(reserva.getFechaFin());
        r.setFechaLimitesPago(reserva.getFechaLimitesPago());
        r.setMontoTotal(reserva.getMontoTotal());
        return r;
    }

    // ─── BUSCAR CON FILTRO ─────────────────────────────────────────────────────

    public List<ReservaDetalleResponse> buscarConFiltro(ReservaFiltroRequest filtro) {

        List<PropiedadDTO> todasPropiedades = propiedadClient.obtenerTodas();
        List<Reserva> reservas = reservaRepository.findAll();

        completarDisponibilidad(reservas, todasPropiedades, filtro.getFechaInicio(), filtro.getFechaFin());

        return todasPropiedades.stream()
                .filter(p -> Boolean.TRUE.equals(p.isDisponible()))
                .filter(p -> cumpleUbicacion(p, filtro.getUbicacion()))
                .filter(p -> cumpleRangoPrecio(p, filtro.getPrecioMin(), filtro.getPrecioMax()))
                .map(p -> mapPropiedadADetalle(p, filtro.getFechaInicio()))
                .collect(Collectors.toList());
    }

    private ReservaDetalleResponse mapPropiedadADetalle(PropiedadDTO propiedad, LocalDateTime fechaInicio) {
        ReservaDetalleResponse dto = new ReservaDetalleResponse();
        dto.setIdPropiedad(propiedad.getIdPropiedad().longValue());
        dto.setUbicacion(propiedad.getUbicacion());
        dto.setEstadoPropiedad(propiedad.getEstadoPropiedad());
        dto.setPrecioBase(propiedad.getPrecio());

        try {
            PrecioDTO precio = obtenerPrecioAplicable(propiedad.getIdPropiedad().longValue(), fechaInicio);
            if (precio != null) {
                dto.setTemporada(precio.getTemporada());
                dto.setMultiplicador(precio.getMultiplicador());
            }
        } catch (Exception e) {
            log.warn("[MS-Reservas] No se pudo obtener precio para propiedad {}", propiedad.getIdPropiedad());
        }

        return dto;
    }

    // ─── CREAR RESERVA ─────────────────────────────────────────────────────────
    public ReservaResponse crearReserva(ReservaCrearRequest request) {

        validarInquilinoNoBloqueado(request.getIdInquilino());
        validarDisponibilidad(request.getIdPropiedad());

        Reserva reserva = new Reserva();
        reserva.setIdPropiedad(request.getIdPropiedad());
        reserva.setIdInquilino(request.getIdInquilino());
        reserva.setFechaInicio(request.getFechaInicio().atStartOfDay());
        reserva.setFechaFin(request.getFechaFin().atStartOfDay());
        reserva.setEstadoReserva(EstadoReserva.PENDIENTE);
        reserva.setFechaReserva(LocalDateTime.now());
        reserva.setFechaLimitesPago(LocalDateTime.now().plusDays(3));
        // El total se calcula antes de publicar: el evento lo lleva y MS-Pagos lo usa para el pago
        reserva.setMontoTotal(calcularMontoTotal(reserva));
        reservaRepository.save(reserva);

        ReservaEventoDTO evento = toReservaEventoDTO(reserva);
        try {
            // Un solo evento: MS-Pagos y MS-Limpieza tienen cada uno su cola conectada a reservas.exchange
            rabbitTemplate.convertAndSend(AppConfig.RESERVAS_EXCHANGE, AppConfig.ROUTING_RESERVA_CREADA, evento);
            log.info("[RabbitMQ] Evento reserva.creada publicado para Reserva ID: {}", reserva.getIdReserva());
        } catch (Exception ex) {
            log.warn("[RabbitMQ] No se pudo publicar reserva.creada; se avisa por Feign a MS-Pagos y MS-Limpieza. Motivo: {}",
                    ex.getMessage());
            avisarReservaCreadaPorFeign(evento);
        }

        return toResponse(reserva);
    }

    // ─── CONFIRMAR RESERVA ─────────────────────────────────────────────────────

    public ReservaResponse confirmarReserva(Long idReserva) {

        Reserva reserva = buscarReservaOException(idReserva);

        if (reserva.getEstadoReserva() != EstadoReserva.PENDIENTE) {
            throw new EstadoReservaInvalidoException(
                    "La reserva no puede confirmarse porque está en estado: " + reserva.getEstadoReserva()
            );
        }

        if (LocalDateTime.now().isAfter(reserva.getFechaLimitesPago())) {
            reserva.setEstadoReserva(EstadoReserva.CANCELADA);
            reservaRepository.save(reserva);
            throw new EstadoReservaInvalidoException("La reserva venció su fecha límite de pago y fue cancelada automáticamente.");
        }

        pagosClient.confirmarPago(idReserva);

        reserva.setEstadoReserva(EstadoReserva.CONFIRMADA);
        reservaRepository.save(reserva);

        propiedadClient.cambiarEstado(reserva.getIdPropiedad());
        enviarConfirmacion(reserva);

        return toResponse(reserva);
    }

    // ─── CANCELAR RESERVA ─────────────────────────────────────────────────────
    public ReservaResponse cancelarReserva(Long idReserva, String motivo) {

        Reserva reserva = buscarReservaOException(idReserva);

        if (reserva.getEstadoReserva() == EstadoReserva.CANCELADA ||
                reserva.getEstadoReserva() == EstadoReserva.FINALIZADA) {
            throw new EstadoReservaInvalidoException(
                    "La reserva no puede cancelarse porque está en estado: " + reserva.getEstadoReserva());
        }

        reserva.setEstadoReserva(EstadoReserva.CANCELADA);
        reservaRepository.save(reserva);

        // El evento lleva cuánto se devuelve; MS-Pagos lo aplica solo si la reserva estaba pagada
        ReservaEventoDTO evento = toReservaEventoDTO(reserva);
        evento.setMontoReembolso(calcularReembolso(reserva));
        evento.setMotivo(motivo);
        try {
            rabbitTemplate.convertAndSend(AppConfig.RESERVAS_EXCHANGE, AppConfig.ROUTING_RESERVA_CANCELADA, evento);
            log.info("[RabbitMQ] Evento reserva.cancelada publicado para Reserva ID: {}", reserva.getIdReserva());
        } catch (Exception ex) {
            // La cancelación ya quedó guardada: sin RabbitMQ se avisa a MS-Pagos por Feign
            log.warn("[RabbitMQ] No se pudo publicar reserva.cancelada para Reserva ID: {}; se avisa por Feign a MS-Pagos. Motivo: {}",
                    reserva.getIdReserva(), ex.getMessage());
            try {
                pagosClient.cancelarPago(reserva.getIdReserva(), evento);
            } catch (Exception feignEx) {
                log.error("[Feign] No se pudo cancelar el pago de la Reserva ID: {}. Motivo: {}",
                        reserva.getIdReserva(), feignEx.getMessage());
            }
        }

        return toResponse(reserva);
    }

    private BigDecimal calcularReembolso(Reserva reserva) {
        long horasRestantes = ChronoUnit.HOURS.between(LocalDateTime.now(), reserva.getFechaInicio());

        if (horasRestantes > 72) return reserva.getMontoTotal();
        if (horasRestantes > 24) return reserva.getMontoTotal().multiply(new BigDecimal("0.5"));
        return BigDecimal.ZERO;
    }

    // ─── FINALIZAR RESERVA ─────────────────────────────────────────────────────

    public ReservaDetalleResponse finalizarReserva(Long idReserva) {

        Reserva reserva = buscarReservaOException(idReserva);

        if (reserva.getEstadoReserva() != EstadoReserva.CONFIRMADA) {
            throw new EstadoReservaInvalidoException(
                    "La reserva no puede finalizarse porque está en estado: " + reserva.getEstadoReserva()
            );
        }

        reserva.setEstadoReserva(EstadoReserva.FINALIZADA);
        reservaRepository.save(reserva);

        rabbitTemplate.convertAndSend(
                AppConfig.RESERVAS_EXCHANGE,
                AppConfig.ROUTING_FINALIZADA,
                toResponse(reserva));
        log.info("[RabbitMQ] Evento reserva.finalizada publicado para Reserva ID: {}",
                reserva.getIdReserva());

        return obtenerParaAdmin(idReserva);
    }

    // ─── OBTENER RESERVAS DE CLIENTE ──────────────────────────────────────────

    public List<ReservaDetalleResponse> obtenerReservasCliente(Long idInquilino,
                                                               LocalDate fechaInicio,
                                                               LocalDate fechaFin) {
        InquilinoDTO inquilino = inquilinosClient.obtenerInquilinoPorId(idInquilino);
        if (inquilino == null) {
            throw new RecursoNoEncontradoException("Inquilino no encontrado con ID: " + idInquilino);
        }

        List<Reserva> reservas = reservaRepository.findByIdInquilino(idInquilino);

        if (fechaInicio != null && fechaFin != null) {
            LocalDateTime inicio = fechaInicio.atStartOfDay();
            LocalDateTime fin = fechaFin.atStartOfDay();
            reservas = reservas.stream()
                    .filter(r -> estaEnRango(r, inicio, fin))
                    .collect(Collectors.toList());
        }

        return reservas.stream()
                .map(r -> enriquecerReserva(r, inquilino))
                .collect(Collectors.toList());
    }

    // ─── HELPERS PRIVADOS ─────────────────────────────────────────────────────

    private Reserva buscarReservaOException(Long idReserva) {
        return reservaRepository.findById(idReserva)
                .orElseThrow(() -> new RecursoNoEncontradoException(
                        "Reserva no encontrada con ID: " + idReserva
                ));
    }

    private boolean validarDisponibilidad(Long idPropiedad) {
        PropiedadDTO propiedad = propiedadClient.obtenerPropiedadPorId(idPropiedad);
        if (propiedad == null) throw new RecursoNoEncontradoException("La propiedad no fue encontrada.");
        if (!Boolean.TRUE.equals(propiedad.isDisponible())) {
            throw new PropiedadNoDisponibleException("La propiedad con ID " + idPropiedad + " ya no está disponible.");
        }
        return true;
    }

    // Total = precio por noche × multiplicador de la temporada × noches
    private BigDecimal calcularMontoTotal(Reserva reserva) {
        PropiedadDTO propiedad = propiedadClient.obtenerPropiedadPorId(reserva.getIdPropiedad());
        PrecioDTO precio = obtenerPrecioAplicable(reserva.getIdPropiedad(), reserva.getFechaInicio());
        double multiplicador = precio != null ? precio.getMultiplicador() : 1.0;

        long numeroDias = ChronoUnit.DAYS.between(reserva.getFechaInicio(), reserva.getFechaFin());
        return propiedad.getPrecio()
                .multiply(BigDecimal.valueOf(multiplicador))
                .multiply(BigDecimal.valueOf(numeroDias));
    }

    // Respaldo cuando RabbitMQ no está disponible: el mismo aviso, pero llamando a cada servicio.
    // Si uno falla, la reserva queda creada igual y el otro servicio recibe su aviso.
    private void avisarReservaCreadaPorFeign(ReservaEventoDTO evento) {
        try {
            pagosClient.crearPago(evento);
        } catch (Exception ex) {
            log.error("[Feign] MS-Pagos no pudo crear el pago de la Reserva ID: {}. Motivo: {}",
                    evento.getIdReserva(), ex.getMessage());
        }
        try {
            limpiezaClient.agendarLimpieza(evento);
        } catch (Exception ex) {
            log.error("[Feign] MS-Limpieza no pudo agendar la limpieza de la Reserva ID: {}. Motivo: {}",
                    evento.getIdReserva(), ex.getMessage());
        }
    }

    // Un inquilino que el administrador bloqueó (MS-Inquilinos) no puede hacer reservas nuevas
    private void validarInquilinoNoBloqueado(Long idInquilino) {
        if (idInquilino == null) {
            throw new IllegalArgumentException("La reserva necesita un inquilino (idInquilino)");
        }
        InquilinoDTO inquilino;
        try {
            inquilino = inquilinosClient.obtenerInquilinoPorId(idInquilino);
        } catch (FeignException.NotFound e) {
            throw new RecursoNoEncontradoException("Inquilino no encontrado con ID: " + idInquilino);
        }
        if (inquilino != null && inquilino.isBloqueado()) {
            throw new AccesoDenegadoException(
                    "Tu cuenta está bloqueada: no puedes hacer reservas nuevas. Escríbenos desde Contacto.");
        }
    }

    private void enviarConfirmacion(Reserva reserva) {
        InquilinoDTO inquilino = inquilinosClient.obtenerInquilinoPorId(reserva.getIdInquilino());
        if (inquilino == null) {
            throw new RecursoNoEncontradoException("Inquilino no encontrado con ID: " + reserva.getIdInquilino());
        }

        // MS-Mensajería acepta mensajes de 3 a 100 caracteres: este queda en unos 70
        DateTimeFormatter formato = DateTimeFormatter.ofPattern("dd-MM-yyyy");
        String contenido = String.format("Tu reserva N° %d está confirmada: del %s al %s. ¡Te esperamos!",
                reserva.getIdReserva(),
                reserva.getFechaInicio().format(formato),
                reserva.getFechaFin().format(formato));

        MensajeriaDTO mensajeDTO = new MensajeriaDTO();
        mensajeDTO.setFecha(LocalDateTime.now());
        mensajeDTO.setContenido(contenido);
        mensajeDTO.setIdEmisor(reserva.getIdReserva());
        mensajeDTO.setIdReceptor(reserva.getIdInquilino());

        try {
            mensajeriaClient.enviarEmail(mensajeDTO);
            log.info("[MS-Reservas] Confirmación enviada al inquilino ID: {}", reserva.getIdInquilino());
        } catch (Exception e) {
            log.error("[MS-Reservas] Error al enviar confirmación al inquilino ID: {}. Error: {}",
                    reserva.getIdInquilino(), e.getMessage());
        }
    }

    private ReservaDetalleResponse enriquecerReserva(Reserva reserva, InquilinoDTO inquilino) {
        ReservaDetalleResponse dto = new ReservaDetalleResponse();
        dto.setIdReserva(reserva.getIdReserva());
        dto.setEstadoReserva(reserva.getEstadoReserva());
        dto.setFechaReserva(reserva.getFechaReserva());
        dto.setFechaInicio(reserva.getFechaInicio());
        dto.setFechaFin(reserva.getFechaFin());
        dto.setFechaLimitesPago(reserva.getFechaLimitesPago());
        dto.setMontoTotal(reserva.getMontoTotal());
        dto.setIdInquilino(inquilino.getIdInquilino());
        dto.setNombre(inquilino.getNombre());
        dto.setEmail(inquilino.getEmail());

        try {
            PropiedadDTO propiedad = propiedadClient.obtenerPropiedadPorId(reserva.getIdPropiedad());
            if (propiedad != null) {
                dto.setIdPropiedad(propiedad.getIdPropiedad().longValue());
                dto.setUbicacion(propiedad.getUbicacion());
                dto.setEstadoPropiedad(propiedad.getEstadoPropiedad());
                dto.setPrecioBase(propiedad.getPrecio());
            }
        } catch (Exception e) {
            log.warn("[MS-Reservas] No se pudo obtener propiedad {} para reserva {}",
                    reserva.getIdPropiedad(), reserva.getIdReserva());
        }

        try {
            PrecioDTO precio = obtenerPrecioAplicable(reserva.getIdPropiedad(), reserva.getFechaInicio());
            if (precio != null) {
                dto.setTemporada(precio.getTemporada());
                dto.setMultiplicador(precio.getMultiplicador());
            }
        } catch (Exception e) {
            log.warn("[MS-Reservas] No se pudo obtener precio para propiedad {}", reserva.getIdPropiedad());
        }

        return dto;
    }

    private void completarDisponibilidad(List<Reserva> reservas, List<PropiedadDTO> propiedades,
                                         LocalDateTime inicio, LocalDateTime fin) {
        if (inicio == null || fin == null) return;

        Set<Long> propiedadesOcupadas = reservas.stream()
                .filter(r -> estaEnRango(r, inicio, fin))
                .filter(r -> r.getEstadoReserva() != null && r.getEstadoReserva() != EstadoReserva.CANCELADA)
                .map(Reserva::getIdPropiedad)
                .collect(Collectors.toSet());

        propiedades.forEach(p -> {
            if (!propiedadesOcupadas.contains(p.getIdPropiedad().longValue())) {
                p.setEstadoPropiedad(EstadoPropiedad.DISPONIBLE);
                p.setDisponible(true);
            }
        });
    }

    private boolean estaEnRango(Reserva reserva, LocalDateTime inicio, LocalDateTime fin) {
        return !reserva.getFechaInicio().isAfter(fin) && !reserva.getFechaFin().isBefore(inicio);
    }

    private boolean cumpleUbicacion(PropiedadDTO p, String ubicacion) {
        return ubicacion == null || ubicacion.isEmpty() || p.getUbicacion().equalsIgnoreCase(ubicacion);
    }

    private boolean cumpleRangoPrecio(PropiedadDTO p, BigDecimal min, BigDecimal max) {
        boolean cumpleMin = (min == null) || (p.getPrecio().compareTo(min) >= 0);
        boolean cumpleMax = (max == null) || (p.getPrecio().compareTo(max) <= 0);
        return cumpleMin && cumpleMax;
    }
    private PrecioDTO obtenerPrecioAplicable(Long idPropiedad, LocalDateTime fechaInicio) {
        List<PrecioDTO> precios = precioClient.obtenerPreciosPorPropiedad(idPropiedad);
        return seleccionarPrecioPorTemporada(precios, fechaInicio);
    }

    private PrecioDTO seleccionarPrecioPorTemporada(List<PrecioDTO> precios, LocalDateTime fechaInicio) {
        if (precios == null || precios.isEmpty()) {
            return null;
        }

        String temporadaReserva = calcularTemporada(fechaInicio);
        return precios.stream()
                .filter(precio -> precio.getTemporada() != null)
                .filter(precio -> precio.getTemporada().equalsIgnoreCase(temporadaReserva))
                .findFirst()
                .orElse(precios.get(0));
    }

    private String calcularTemporada(LocalDateTime fechaInicio) {
        int mes = fechaInicio != null ? fechaInicio.getMonthValue() : LocalDate.now().getMonthValue();

        if (mes == 12 || mes == 1 || mes == 2) {
            return "Alta";
        }
        if (mes >= 6 && mes <= 8) {
            return "Baja";
        }
        return "Media";
    }
    // VISTA CLIENTE (inquilino)
    public ReservaResponse obtenerParaCliente(Long idReserva) {
        Reserva reserva = buscarReservaOException(idReserva);
        return toResponse(reserva);
    }

    // ─── VISTA ADMIN ──────────────────────────────────────────────────────────
    public ReservaDetalleResponse obtenerParaAdmin(Long idReserva) {
        Reserva reserva = buscarReservaOException(idReserva);

        InquilinoDTO inquilino = null;
        try {
            inquilino = inquilinosClient.obtenerInquilinoPorId(reserva.getIdInquilino());
        } catch (Exception e) {
            log.warn("[MS-Reservas] No se pudo obtener inquilino {} para admin", reserva.getIdInquilino());
        }

        InquilinoDTO inquilinoFinal = (inquilino != null) ? inquilino : new InquilinoDTO();
        return enriquecerReserva(reserva, inquilinoFinal);
    }

    private ReservaEventoDTO toReservaEventoDTO(Reserva reserva) {
        ReservaEventoDTO dto = new ReservaEventoDTO();
        dto.setIdReserva(reserva.getIdReserva());
        dto.setIdPropiedad(reserva.getIdPropiedad());
        dto.setIdInquilino(reserva.getIdInquilino());
        dto.setMontoTotal(reserva.getMontoTotal());
        dto.setFechaVencimiento(reserva.getFechaLimitesPago());
        dto.setFechaFin(reserva.getFechaFin());
        dto.setEstadoReserva(reserva.getEstadoReserva().name());
        return dto;
    }
}
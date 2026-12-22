package com.HomeRentSolution.ms_reservas.client;

import com.HomeRentSolution.ms_reservas.dto.ms.ReservaEventoDTO;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.*;

@FeignClient(name = "ms-pagos", url = "${ms.pagos.url}")
public interface PagosClient {

    @PostMapping("/api/v1/pagos")
    void crearPago(@RequestBody ReservaEventoDTO pagoRequest);

    @PutMapping("/api/v1/pagos/{id}/confirmar")
    void confirmarPago(@PathVariable("id") Long idReserva);

    // Respaldo de reserva.cancelada cuando RabbitMQ no está disponible
    @PutMapping("/api/v1/pagos/reserva/{id}/cancelar")
    void cancelarPago(@PathVariable("id") Long idReserva, @RequestBody ReservaEventoDTO evento);
}
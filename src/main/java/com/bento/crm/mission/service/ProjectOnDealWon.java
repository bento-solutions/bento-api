package com.bento.crm.mission.service;

import com.bento.crm.deal.repository.DealRepository;
import com.bento.crm.stock.event.StockEvents;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** A deal that is won gets its project, in the same transaction as the deal's save. */
@Component
@RequiredArgsConstructor
public class ProjectOnDealWon {

    private final MissionDealService missionDealService;
    private final DealRepository dealRepository;

    @EventListener
    @Transactional
    public void onDealWon(StockEvents.DealWon e) {
        dealRepository.flush(); // the deal and its lines must be in the table the project is made from
        missionDealService.ensureForDeal(e.organizationId(), e.dealId());
    }

    /** A won deal saved again (still won) gets its project if it had none, e.g. once it has a customer. */
    @EventListener
    @Transactional
    public void onDealChanged(StockEvents.DealChanged e) {
        onDealWon(new StockEvents.DealWon(e.organizationId(), e.dealId()));
    }
}

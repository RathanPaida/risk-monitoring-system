package com.rathan.riskmonitor.rules;

import com.rathan.riskmonitor.alert.Alert;
import com.rathan.riskmonitor.alert.AlertService;
import com.rathan.riskmonitor.transaction.Customer;
import com.rathan.riskmonitor.transaction.Transaction;
import com.rathan.riskmonitor.transaction.TransactionRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

@Service
public class RuleEngine {

    private final List<Rule> rules;
    private final AlertService alertService;
    private final TransactionRepository transactionRepository;

    public RuleEngine(List<Rule> rules, AlertService alertService, TransactionRepository transactionRepository) {
        this.rules = rules;
        this.alertService = alertService;
        this.transactionRepository = transactionRepository;
    }

    public List<Rule> getRules() {
        return rules;
    }

    /**
     * Evaluates every detector against the account's history. Call this before the transaction
     * is persisted so the history excludes it, which is the same view bulk replay and the ML
     * training pipeline use; otherwise online and replayed results would drift apart.
     */
    public List<RuleHit> evaluate(Transaction transaction) {
        Customer customer = transaction.getAccount() != null ? transaction.getAccount().getCustomer() : null;
        RuleContext context = new DefaultRuleContext(transactionRepository, customer);

        List<RuleHit> hits = new ArrayList<>();
        for (Rule rule : rules) {
            Optional<RuleHit> hit = rule.evaluate(transaction, context);
            hit.ifPresent(hits::add);
        }
        return hits;
    }

    /** Persists one OPEN alert (and its audit entry) per hit for an already-saved transaction. */
    @Transactional
    public List<Alert> raiseAlerts(Transaction persistedTransaction, List<RuleHit> hits) {
        List<Alert> alerts = new ArrayList<>(hits.size());
        for (RuleHit hit : hits) {
            alerts.add(alertService.createAlert(persistedTransaction, hit.getRuleName(), hit.getSeverity(), hit.getReason()));
        }
        return alerts;
    }

    @Transactional
    public List<Alert> processTransaction(Transaction transaction) {
        return raiseAlerts(transaction, evaluate(transaction));
    }
}

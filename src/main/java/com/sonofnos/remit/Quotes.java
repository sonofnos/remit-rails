package com.sonofnos.remit;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

interface Quotes extends JpaRepository<Quote, UUID> {}

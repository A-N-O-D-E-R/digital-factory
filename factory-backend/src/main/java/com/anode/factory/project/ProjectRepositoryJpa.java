package com.anode.factory.project;

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

interface ProjectRepositoryJpa extends JpaRepository<Project, String> {

    List<Project> findAllByOrderByKey();
}
